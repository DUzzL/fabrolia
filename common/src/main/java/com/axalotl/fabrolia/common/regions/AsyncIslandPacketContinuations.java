package com.axalotl.fabrolia.common.regions;

import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.PacketType;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.TickTask;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.util.TaskChainer;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Ownership bridge for vanilla play-packet continuations crossing an async boundary.
 *
 * <p>A {@link ContinuationOwner} binds listener, player, A5 state, and lifecycle epoch. Player-life work
 * ({@link #enqueueMain}: portals, End credits, held maps) becomes a no-op once that life ends; connection
 * work ({@link #enqueueListener}, {@link #enqueuePlayer}: chat, signed commands, signs, books) runs on
 * whichever {@code listener.player} is active and drops only when the connection leaves.
 *
 * <p>Internal packets are absent from {@link AsyncIslandPacketPolicy}'s allow-list so fail-closed lookup
 * routes them to the sticky Main FIFO. They have no protocol codec and cannot arrive from a client.
 */
public final class AsyncIslandPacketContinuations {

    private static final PacketType<MainContinuationPacket> MAIN_CONTINUATION_TYPE =
            new PacketType<>(PacketFlow.SERVERBOUND, Identifier.fromNamespaceAndPath("fabrolia", "a5_main_packet_continuation"));
    private static final PacketType<ListenerContinuationPacket> LISTENER_CONTINUATION_TYPE =
            new PacketType<>(PacketFlow.SERVERBOUND, Identifier.fromNamespaceAndPath("fabrolia", "a5_listener_packet_continuation"));
    private static final PacketType<MainCommandContinuationPacket> MAIN_COMMAND_CONTINUATION_TYPE =
            new PacketType<>(PacketFlow.SERVERBOUND, Identifier.fromNamespaceAndPath("fabrolia", "a5_main_command_continuation"));
    private static final PacketType<ChatSessionPublicationPacket> CHAT_SESSION_TYPE =
            new PacketType<>(PacketFlow.SERVERBOUND, Identifier.fromNamespaceAndPath("fabrolia", "a5_chat_session_publication"));
    /**
     * Stack of running command tasks on this thread via {@link MainCommandTaskFrame#outer} (managed blocks may nest).
     */
    private static final ThreadLocal<MainCommandTaskFrame> MAIN_COMMAND_TASK = new ThreadLocal<>();
    /** Nested command task starts (any listener); same-listener tasks defer without entering their body. */
    static final LongAdder NESTED_COMMAND_TASKS = new LongAdder();

    private AsyncIslandPacketContinuations() {}

    /** Opaque exact-lifecycle capability captured before an async boundary. */
    public static final class ContinuationOwner {
        private final ServerGamePacketListenerImpl listener;
        private final ServerPlayer player;
        private final AsyncIslandPlayerTicks.PlayerState state;
        private final ServerLevel level;
        private final RegionizedServer runtime;
        private final long lifecycleEpoch;

        private ContinuationOwner(ServerGamePacketListenerImpl listener,
                                  ServerPlayer player,
                                  AsyncIslandPlayerTicks.PlayerState state,
                                  ServerLevel level,
                                  RegionizedServer runtime,
                                  long lifecycleEpoch) {
            this.listener = listener;
            this.player = player;
            this.state = state;
            this.level = level;
            this.runtime = runtime;
            this.lifecycleEpoch = lifecycleEpoch;
        }
    }

    /** Captures the A5 listener/player generation, or {@code null} outside A5 (caller keeps vanilla path). */
    public static ContinuationOwner capture(ServerGamePacketListenerImpl listener) {
        if (listener == null || !(listener instanceof AsyncIslandListenerAccess listenerAccess)) {
            return null;
        }
        ServerPlayer player = listener.player;
        if (!(player instanceof PlayerTickPhaseStamp lifecycle)
                || AsyncIslandPlayerTicks.classifyPlayer(player) == null
                || player.connection != listener
                || !(player.level() instanceof ServerLevel level)) {
            return null;
        }
        RegionizedServer runtime = RegionScheduler.forLevel(level);
        if (!AsyncIslandPlayerTicks.enabledForAsync(runtime)) return null;
        AsyncIslandPlayerTicks.PlayerState state = listenerAccess.fabrolia$asyncIslandPlayerState();
        if (state == null) return null;
        return new ContinuationOwner(listener, player, state, level, runtime, lifecycle.fabrolia$playerLifecycleEpoch());
    }

    /** Key installation belongs to the listener's ordered chat chain, not player lifecycle or latest decoder key. */
    public static final class ChatSessionOwner {
        private final ServerGamePacketListenerImpl listener;
        private final AsyncIslandPlayerTicks.PlayerState state;

        private ChatSessionOwner(ContinuationOwner owner) {
            this.listener = owner.listener;
            this.state = owner.state;
        }
    }

    public static ChatSessionOwner captureChatSession(ContinuationOwner owner) {
        return owner == null ? null : new ChatSessionOwner(owner);
    }

    /** Preserves FutureChain ordering while publishing into the Main FIFO. */
    public static boolean enqueueChatSession(ChatSessionOwner owner, Runnable continuation) {
        Objects.requireNonNull(continuation, "continuation");
        if (owner == null) return false;
        if (!isCurrent(owner, owner.listener)) return true;
        if (AsyncIslandPlayerTicks.enqueuePacket(new ChatSessionPublicationPacket(owner, continuation), owner.listener)) {
            return true;
        }
        // Disabled A5 may return to vanilla, but a replaced listener must never regain inline work.
        return !isCurrent(owner, owner.listener);
    }

    private static boolean isCurrent(ChatSessionOwner owner, ServerGamePacketListenerImpl listener) {
        return connectionStays(owner.listener, owner.state, listener);
    }

    private static boolean connectionStays(ServerGamePacketListenerImpl expected,
                                           AsyncIslandPlayerTicks.PlayerState state,
                                           ServerGamePacketListenerImpl listener) {
        if (listener != expected || listener.player == null
                || listener.player.connection != listener
                || !listener.isAcceptingMessages()
                || !(listener instanceof AsyncIslandListenerAccess access)
                || access.fabrolia$asyncIslandPlayerState() != state) {
            return false;
        }
        synchronized (state) {
            return !state.mainDisconnectPending
                    && state.session.view().phase() != IslandPlayerTurnSession.Phase.DISCONNECTED;
        }
    }

    /**
     * Routes a connection-owned inventory completion (book edit) to the listener's current player lane.
     * Returns {@code true} if A5 owns it (including stale/dropped); {@code false} falls back to vanilla.
     */
    public static boolean enqueuePlayer(ContinuationOwner owner, String operation, Runnable continuation) {
        Objects.requireNonNull(continuation, "continuation");
        if (owner == null) return false;
        if (!connectionStays(owner)) return true;
        if (!connectionVenueActive(owner)) return false;
        // Client-controlled rate: drops on disconnect or flood instead of fail-stopping.
        AsyncIslandPlayerTicks.ClientRoutedOffer offer = AsyncIslandPlayerTicks.offerClientRoutedMutation(
                owner.listener.player, operation, (runtime, region, island) -> {
                    if (connectionStays(owner)) continuation.run();
                });
        if (offer != AsyncIslandPlayerTicks.ClientRoutedOffer.NOT_OWNED) return true;
        return rejectedConnectionPublication(owner, "player");
    }

    /**
     * Appends connection-owned packet work (chat, signed command args, signs) to the listener's Main FIFO.
     * Returns {@code true} if A5 owns it (including after disconnect); {@code false} falls back to vanilla.
     */
    public static boolean enqueueListener(ContinuationOwner owner, String operation, Runnable continuation) {
        Objects.requireNonNull(continuation, "continuation");
        if (owner == null) return false;
        if (!connectionStays(owner)) return true;
        if (!connectionVenueActive(owner)) return false;
        boolean accepted = AsyncIslandPlayerTicks.enqueuePacket(
                new ListenerContinuationPacket(owner, normalized(operation), continuation), owner.listener);
        return accepted || rejectedConnectionPublication(owner, "listener");
    }

    /**
     * Appends player-life completion work to the listener's sticky Main FIFO; cancelled if that player life ends.
     * Returns {@code true} if A5 owns it (including stale); {@code false} falls back to vanilla.
     */
    public static boolean enqueueMain(ContinuationOwner owner, String operation, Runnable continuation) {
        Objects.requireNonNull(continuation, "continuation");
        if (owner == null) return false;
        if (!isCurrent(owner, owner.listener)) return true;
        if (disconnected(owner)) return true;
        if (!venueActive(owner)) return false;
        boolean accepted = AsyncIslandPlayerTicks.enqueuePacket(
                new MainContinuationPacket(owner, normalized(operation), continuation), owner.listener);
        if (accepted) return true;
        return rejectedPublication(owner, "Main");
    }

    /** {@link #enqueueListener} for chat stage two, placed ahead of packets that arrived after it. */
    public static boolean enqueueMainChatStageTwo(ContinuationOwner owner, String operation, Runnable continuation) {
        Objects.requireNonNull(continuation, "continuation");
        if (owner == null) return false;
        if (!connectionStays(owner)) return true;
        if (!connectionVenueActive(owner)) return false;
        boolean accepted = AsyncIslandPlayerTicks.enqueueChatStageTwo(
                new ListenerContinuationPacket(owner, normalized(operation), continuation), owner.listener);
        return accepted || rejectedConnectionPublication(owner, "chat");
    }

    /**
     * Publishes a command marker in the listener FIFO and returns its tagged task for vanilla's server queue.
     * {@code null} means not retained (caller uses vanilla {@code server.execute}); non-null is owned once by A5.
     */
    public static Runnable enqueueMainCommand(
            ContinuationOwner owner, String operation, Runnable continuation) {
        Objects.requireNonNull(continuation, "continuation");
        if (owner == null || !isCurrent(owner, owner.listener) || disconnected(owner) || !venueActive(owner)) {
            return null;
        }
        MainCommandContinuationPacket packet = new MainCommandContinuationPacket(owner, continuation);
        MainCommandTask task = new MainCommandTask(owner, packet);
        packet.bindTask(task);
        // Chat command stage two goes ahead of packets that arrived after the command.
        boolean accepted = AsyncIslandPlayerTicks.enqueueChatStageTwo(
                packet, owner.listener);
        if (!accepted) {
            rejectedPublication(owner, "Main command");
            return null;
        }
        if (!AsyncIslandPlayerTicks.ownsQueuedMainCommand(owner.state, owner.listener, packet)) {
            if (!isCurrent(owner, owner.listener) || disconnected(owner) || !venueActive(owner)) {
                return null;
            }
            throw new IllegalStateException(
                    "A5 accepted a current Main command continuation without retaining its exact marker");
        }
        return task;
    }

    /**
     * Registers a callback at a vanilla async boundary without self-refusing when A5 is disabled behind
     * Main's exclusive turn (an unowned Netty publisher is not a regional simulation body). Failures remain fatal.
     */
    public static <T> T register(ContinuationOwner owner, Supplier<T> registration) {
        Objects.requireNonNull(registration, "registration");
        if (owner == null) {
            RegionScheduler.throwWorkerFailureIfAny();
            try {
                T result = registration.get();
                RegionScheduler.throwWorkerFailureIfAny();
                return result;
            } catch (Throwable failure) {
                IslandCommands.publishAndPropagate(failure);
                throw new AssertionError("unreachable");
            }
        }
        AtomicReference<T> result = new AtomicReference<>();
        RegionScheduler.runSuccessBodyIfHealthy(() -> result.set(registration.get()));
        return result.get();
    }

    /** Wraps the signed-command TaskChainer so consumers re-enter the listener's Main FIFO in vanilla order. */
    public static TaskChainer mainTaskChainer(ContinuationOwner owner, TaskChainer vanilla, String operation) {
        Objects.requireNonNull(vanilla, "vanilla");
        String label = normalized(operation);
        return new TaskChainer() {
            @Override
            public <T> void append(CompletableFuture<T> future, Consumer<T> consumer) {
                Objects.requireNonNull(future, "future");
                Objects.requireNonNull(consumer, "consumer");
                Consumer<T> routed = value ->
                        VanillaOutcome.runIfHealthy(() -> {
                            Runnable body = () -> consumer.accept(value);
                            if (!enqueueListener(owner, label, body)) {
                                consumer.accept(value);
                            }
                        });
                register(owner, () -> {
                    vanilla.append(future, routed);
                    return null;
                });
            }
        };
    }

    private static boolean isCurrent(ContinuationOwner owner,
                                     ServerGamePacketListenerImpl listener) {
        if (listener != owner.listener || listener.player != owner.player
                || owner.player.connection != listener || owner.player.isRemoved()
                || owner.player.level() != owner.level
                || RegionScheduler.forLevel(owner.level) != owner.runtime
                || !(listener instanceof AsyncIslandListenerAccess listenerAccess)
                || listenerAccess.fabrolia$asyncIslandPlayerState() != owner.state
                || !(owner.player instanceof PlayerTickPhaseStamp lifecycle)) {
            return false;
        }
        return lifecycle.fabrolia$playerLifecycleEpoch() == owner.lifecycleEpoch;
    }

    private static boolean venueActive(ContinuationOwner owner) {
        return owner.player.level() == owner.level
                && RegionScheduler.forLevel(owner.level) == owner.runtime
                && AsyncIslandPlayerTicks.enabledForAsync(owner.runtime);
    }

    private static boolean connectionStays(ContinuationOwner owner) {
        return connectionStays(owner.listener, owner.state, owner.listener);
    }

    private static boolean connectionVenueActive(ContinuationOwner owner) {
        ServerPlayer player = owner.listener.player;
        return AsyncIslandPlayerTicks.classifyPlayer(player) != null
                && player.level() instanceof ServerLevel level
                && AsyncIslandPlayerTicks.enabledForAsync(RegionScheduler.forLevel(level));
    }

    /** {@link #rejectedPublication} for work of the connection. */
    private static boolean rejectedConnectionPublication(ContinuationOwner owner, String lane) {
        if (!connectionStays(owner)) return true;
        if (!connectionVenueActive(owner)) return false;
        throw new IllegalStateException(
                "A5 rejected a current active " + lane + " packet continuation");
    }

    /** Revalidates a false lower-seam result without converting stale work to inline. */
    private static boolean rejectedPublication(ContinuationOwner owner, String lane) {
        if (!isCurrent(owner, owner.listener) || disconnected(owner)) return true;
        if (!venueActive(owner)) return false;
        throw new IllegalStateException("A5 rejected a current active " + lane + " packet continuation");
    }

    private static boolean disconnected(ContinuationOwner owner) {
        synchronized (owner.state) {
            return owner.state.mainDisconnectPending
                    || owner.state.session.view().phase() == IslandPlayerTurnSession.Phase.DISCONNECTED;
        }
    }

    private static String normalized(String operation) {
        return operation == null || operation.isBlank() ? "packet-continuation" : operation;
    }

    static boolean isMainCommandPacket(Packet<?> packet) {
        return packet instanceof MainCommandContinuationPacket;
    }

    static boolean exactMainCommandTaskActive(Packet<?> packet, ServerGamePacketListenerImpl listener) {
        MainCommandTaskFrame frame = MAIN_COMMAND_TASK.get();
        return frame != null && frame.packet == packet && frame.listener == listener && frame.task.baton.running();
    }

    private static MainCommandTaskFrame requireExactFrame(
            Packet<?> packet, ServerGamePacketListenerImpl listener, String action) {
        MainCommandTaskFrame frame = MAIN_COMMAND_TASK.get();
        if (frame == null || frame.packet != packet || frame.listener != listener) {
            throw new IllegalStateException("A5 Main command " + action + " lost its exact running task");
        }
        return frame;
    }

    static void deferExactMainCommandTask(Packet<?> packet, ServerGamePacketListenerImpl listener) {
        requireExactFrame(packet, listener, "deferral").task.baton.deferRunning();
    }

    static void completeExactMainCommandTask(Packet<?> packet, ServerGamePacketListenerImpl listener) {
        requireExactFrame(packet, listener, "completion").task.baton.completeRunning();
    }

    static boolean exactMainCommandBodyEntered(Packet<?> packet, ServerGamePacketListenerImpl listener) {
        return requireExactFrame(packet, listener, "body receipt").task.bodyEntered;
    }

    /** True if a command task of the same listener is already running further up the stack (managed block nesting). */
    static boolean exactMainCommandListenerTaskBelow(Packet<?> packet, ServerGamePacketListenerImpl listener) {
        return requireExactFrame(packet, listener, "stack read").listenerTaskBelow();
    }

    static boolean deferredExactMainCommand(Packet<?> packet, ServerGamePacketListenerImpl listener) {
        if (!(packet instanceof MainCommandContinuationPacket command) || command.owner.listener != listener) {
            return false;
        }
        MainCommandTask task = command.task;
        return task != null && task.baton.deferred();
    }

    /**
     * Publishes one later physical-Main slot for a deferred, unentered command body.
     * DEFERRED -> QUEUED CAS precedes scheduling so concurrent predecessors cannot duplicate tasks;
     * a failed schedule deliberately leaves QUEUED (never retried).
     */
    static void scheduleDeferredExactMainCommand(Packet<?> packet, ServerGamePacketListenerImpl listener) {
        if (!(packet instanceof MainCommandContinuationPacket command)
                || command.owner.listener != listener || command.task == null) {
            throw new IllegalStateException("A5 deferred Main command lost its packet/task identity");
        }
        command.task.scheduleDeferred();
    }

    private record MainContinuationPacket(ContinuationOwner owner, String operation, Runnable continuation)
            implements Packet<ServerGamePacketListenerImpl>, InProcessListenerPacket {

        @Override
        public PacketType<? extends Packet<ServerGamePacketListenerImpl>> type() {
            return MAIN_CONTINUATION_TYPE;
        }

        @Override
        public void handle(ServerGamePacketListenerImpl listener) {
            if (isCurrent(owner, listener) && !disconnected(owner)) {
                continuation.run();
            }
        }
    }

    private record ListenerContinuationPacket(ContinuationOwner owner, String operation, Runnable continuation)
            implements Packet<ServerGamePacketListenerImpl>, InProcessListenerPacket {

        @Override
        public PacketType<? extends Packet<ServerGamePacketListenerImpl>> type() {
            return LISTENER_CONTINUATION_TYPE;
        }

        @Override
        public void handle(ServerGamePacketListenerImpl listener) {
            if (connectionStays(owner.listener, owner.state, listener)) continuation.run();
        }
    }

    private record ChatSessionPublicationPacket(ChatSessionOwner owner, Runnable continuation)
            implements Packet<ServerGamePacketListenerImpl>, InProcessListenerPacket {
        @Override
        public PacketType<? extends Packet<ServerGamePacketListenerImpl>> type() {
            return CHAT_SESSION_TYPE;
        }

        @Override
        public void handle(ServerGamePacketListenerImpl listener) {
            if (isCurrent(owner, listener)) continuation.run();
        }
    }

    /** Fail-closed marker consumable only by its tagged task. */
    private static final class MainCommandContinuationPacket
            implements Packet<ServerGamePacketListenerImpl>, InProcessListenerPacket {
        private final ContinuationOwner owner;
        private final Runnable continuation;
        private volatile MainCommandTask task;

        private MainCommandContinuationPacket(ContinuationOwner owner, Runnable continuation) {
            this.owner = owner;
            this.continuation = continuation;
        }

        private void bindTask(MainCommandTask candidate) {
            if (candidate == null || task != null) {
                throw new IllegalStateException("A5 Main command packet task was bound more than once");
            }
            task = candidate;
        }

        @Override
        public PacketType<? extends Packet<ServerGamePacketListenerImpl>> type() {
            return MAIN_COMMAND_CONTINUATION_TYPE;
        }

        @Override
        public void handle(ServerGamePacketListenerImpl listener) {
            if (!exactMainCommandTaskActive(this, listener)) {
                throw new IllegalStateException("A5 Main command marker escaped its exact tagged task");
            }
            MainCommandTaskFrame frame = MAIN_COMMAND_TASK.get();
            frame.task.markBodyEntered();
            if (frame.cleanFence) {
                PlayerCommandFenceScope.runCleanMainTask(frame.task.server, listener, this, continuation);
            } else {
                continuation.run();
            }
        }
    }

    /** MC-free exact-once state machine for an unentered command body baton. */
    static final class MainCommandBaton {
        static final int NEW = 0;
        static final int RUNNING = 1;
        static final int DEFERRED = 2;
        static final int QUEUED = 3;
        static final int COMPLETE = 4;

        private final AtomicInteger phase = new AtomicInteger(NEW);

        void beginRun() {
            int observed = phase.get();
            if ((observed != NEW && observed != QUEUED) || !phase.compareAndSet(observed, RUNNING)) {
                throw new IllegalStateException("A5 Main command task entered from baton phase " + phase.get());
            }
        }

        void deferRunning() {
            if (!phase.compareAndSet(RUNNING, DEFERRED)) {
                throw new IllegalStateException("A5 Main command deferral lost its running baton");
            }
        }

        void reserveDeferredSchedule() {
            if (!phase.compareAndSet(DEFERRED, QUEUED)) {
                throw new IllegalStateException("A5 Main command schedule lost its deferred baton");
            }
        }

        void completeRunning() {
            if (!phase.compareAndSet(RUNNING, COMPLETE)) {
                throw new IllegalStateException("A5 Main command completion lost its running baton");
            }
        }

        boolean running() {
            return phase.get() == RUNNING;
        }

        boolean deferred() {
            return phase.get() == DEFERRED;
        }
    }

    private static final class MainCommandTask implements Runnable {
        private final ContinuationOwner owner;
        private final MainCommandContinuationPacket packet;
        private final MinecraftServer server;
        private final MainCommandBaton baton = new MainCommandBaton();
        private boolean bodyEntered;

        private MainCommandTask(ContinuationOwner owner, MainCommandContinuationPacket packet) {
            this.owner = owner;
            this.packet = packet;
            this.server = Objects.requireNonNull(owner.level.getServer(), "command server");
        }

        /**
         * A managed block on Main (respawn spawn-chunk wait, /reload) can pump another command task onto
         * the stack. Frames stack via {@code outer}; nested tasks are never {@code cleanFence}, and a
         * same-listener command defers until the outer task finishes.
         */
        @Override
        public void run() {
            MainCommandTaskFrame outer = MAIN_COMMAND_TASK.get();
            for (MainCommandTaskFrame below = outer; below != null; below = below.outer) {
                if (below.task == this) {
                    throw new IllegalStateException("A5 Main command task re-entered itself");
                }
            }
            baton.beginRun();
            if (outer != null) NESTED_COMMAND_TASKS.increment();
            MainCommandTaskFrame frame = new MainCommandTaskFrame(packet, owner.listener, this,
                    outer == null && RconCommandFenceScope.exactMonitorFreeMainTask(server), outer);
            MAIN_COMMAND_TASK.set(frame);
            Throwable failure = null;
            try {
                AsyncIslandPlayerTicks.drainExactMainCommand(owner.state, owner.listener, packet, server);
                if (baton.running()) {
                    throw new IllegalStateException("A5 Main command task returned without completing or deferring");
                }
                if (frame.listenerTaskBelow() && !baton.deferred()) {
                    throw new IllegalStateException("A5 Main command task ran inside a command task of its listener");
                }
            } catch (Throwable t) {
                failure = t;
            }
            // Restore outer frame even on failure; a mismatched top frame indicates a leaked nested frame.
            MainCommandTaskFrame top = MAIN_COMMAND_TASK.get();
            if (outer == null) MAIN_COMMAND_TASK.remove();
            else MAIN_COMMAND_TASK.set(outer);
            if (top != frame) {
                failure = FailStops.mergeFailure(failure, new IllegalStateException(
                        "A5 Main command task returned over a frame it did not push"));
            }
            if (failure != null) FailStops.rethrow(failure);
        }

        private void scheduleDeferred() {
            baton.reserveDeferredSchedule();
            server.schedule(new TickTask(server.getTickCount(),
                    () -> RegionScheduler.runSuccessBodyIfHealthy(this)));
        }

        private void markBodyEntered() {
            if (bodyEntered) {
                throw new IllegalStateException("A5 Main command continuation body entered more than once");
            }
            bodyEntered = true;
        }
    }

    private record MainCommandTaskFrame(
            MainCommandContinuationPacket packet,
            ServerGamePacketListenerImpl listener,
            MainCommandTask task,
            boolean cleanFence,
            MainCommandTaskFrame outer) {

        boolean listenerTaskBelow() {
            for (MainCommandTaskFrame below = outer; below != null; below = below.outer) {
                if (below.listener == listener) return true;
            }
            return false;
        }
    }
}
