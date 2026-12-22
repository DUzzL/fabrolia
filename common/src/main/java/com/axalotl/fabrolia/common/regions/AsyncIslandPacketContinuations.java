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
 * Ownership bridge for vanilla play-packet work which crosses an asynchronous
 * completion boundary after its ingress envelope has returned.
 *
 * <p>A {@link ContinuationOwner} authenticates the exact listener, player object,
 * listener-lifetime A5 sequencer and cooperative lifecycle generation which
 * started the work.  Work of one player life ({@link #enqueueMain}: a portal, the End
 * credits, a held map) becomes a no-op once that life ended. Work of the client's packets (chat, a
 * signed command argument, a sign's text, a book) belongs to the connection: vanilla runs it for
 * whoever is {@code listener.player} by then, also after a teleport, a mount or a respawn, and drops
 * it only once the connection left ({@link #enqueueListener}, {@link #enqueuePlayer}).
 *
 * <p>Player-bound completions use internal packets in the same sticky physical-Main
 * listener FIFO as decoded Main packets. Unlike owed routed mutations, these
 * completions may be discarded when their captured player lifetime ends. Their
 * classes are deliberately absent from {@link AsyncIslandPacketPolicy}'s audited
 * vanilla allow-list, so the exact-class fail-closed rule places them in the Main
 * FIFO. Publication happens before the current Main drain can expose its empty
 * marker and keeps a new island reservation behind the continuation.
 *
 * <p>The internal packet is never registered with a protocol codec and can never be
 * received from a client.  It exists only as a typed entry in the in-process A5
 * listener lane.
 */
public final class AsyncIslandPacketContinuations {

    private static final PacketType<MainContinuationPacket> MAIN_CONTINUATION_TYPE =
            new PacketType<>(PacketFlow.SERVERBOUND,
                    Identifier.fromNamespaceAndPath(
                            "fabrolia", "a5_main_packet_continuation"));
    private static final PacketType<ListenerContinuationPacket> LISTENER_CONTINUATION_TYPE =
            new PacketType<>(PacketFlow.SERVERBOUND,
                    Identifier.fromNamespaceAndPath(
                            "fabrolia", "a5_listener_packet_continuation"));
    private static final PacketType<MainCommandContinuationPacket>
            MAIN_COMMAND_CONTINUATION_TYPE =
            new PacketType<>(PacketFlow.SERVERBOUND,
                    Identifier.fromNamespaceAndPath(
                            "fabrolia", "a5_main_command_continuation"));
    private static final PacketType<ChatSessionPublicationPacket> CHAT_SESSION_TYPE =
            new PacketType<>(PacketFlow.SERVERBOUND,
                    Identifier.fromNamespaceAndPath(
                            "fabrolia", "a5_chat_session_publication"));
    /**
     * The innermost running command task of this thread. Frames form a stack through
     * {@link MainCommandTaskFrame#outer}: a vanilla managed block below a running task pumps the
     * server queue and may run another command task ({@link MainCommandTask#run}).
     */
    private static final ThreadLocal<MainCommandTaskFrame> MAIN_COMMAND_TASK =
            new ThreadLocal<>();
    /**
     * Command tasks that started while another command task ran further up the stack, of any listener.
     * It counts starts, not nested bodies: a task of the same listener as a task below it only defers
     * and runs later as a top-level task (counted in {@code NESTED_COMMAND_DEFERRALS} instead), and a
     * nested task of another listener may defer as well (a FIFO predecessor of its own).
     */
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

    /**
     * Captures the exact A5 listener/player generation, or {@code null} when this
     * handler is running outside A5's supported player envelope.  A null token is
     * an instruction to preserve the unmodified vanilla continuation path.
     */
    public static ContinuationOwner capture(
            ServerGamePacketListenerImpl listener) {
        if (listener == null
                || !(listener instanceof AsyncIslandListenerAccess listenerAccess)) {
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
        AsyncIslandPlayerTicks.PlayerState state =
                listenerAccess.fabrolia$asyncIslandPlayerState();
        if (state == null) return null;
        return new ContinuationOwner(listener, player, state, level, runtime,
                lifecycle.fabrolia$playerLifecycleEpoch());
    }

    /**
     * A key installation belongs to the listener's ordered chat chain, not to the
     * player lifecycle or the latest decoder key. A newer decoder may already be
     * installed while this key still precedes signed messages in FutureChain.
     * Vanilla's callback uses the current player, including a respawn successor.
     */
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

    /** Keeps the original FutureChain ordering while publishing into the Main FIFO. */
    public static boolean enqueueChatSession(ChatSessionOwner owner,
                                              Runnable continuation) {
        Objects.requireNonNull(continuation, "continuation");
        if (owner == null) return false;
        if (!isCurrent(owner, owner.listener)) return true;
        if (AsyncIslandPlayerTicks.enqueuePacket(
                new ChatSessionPublicationPacket(owner, continuation), owner.listener)) {
            return true;
        }
        // Disabled A5 may return the exact vanilla executor its body, but a
        // concurrent listener replacement must never regain inline work.
        return !isCurrent(owner, owner.listener);
    }

    private static boolean isCurrent(ChatSessionOwner owner,
                                     ServerGamePacketListenerImpl listener) {
        return connectionStays(owner.listener, owner.state, listener);
    }

    /** Whether {@code listener} is still the play listener that started the work and has not left. */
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
                    && state.session.view().phase()
                    != IslandPlayerTurnSession.Phase.DISCONNECTED;
        }
    }

    /**
     * Routes a completion that changes the player's inventory (the text of a book) through the exact
     * routed-mutation lane of the listener's current player.
     *
     * @return {@code true} when A5 owns the completion, including a stale token;
     *         {@code false} returns the body to the original vanilla execution path.
     */
    public static boolean enqueuePlayer(ContinuationOwner owner, String operation,
                                        Runnable continuation) {
        Objects.requireNonNull(continuation, "continuation");
        if (owner == null) return false;
        if (!connectionStays(owner)) return true;
        if (!connectionVenueActive(owner)) return false;
        // The player's client decides how many of these exist: the offer never
        // fail-stops for a disconnecting listener or a flood, it drops them.
        AsyncIslandPlayerTicks.ClientRoutedOffer offer = AsyncIslandPlayerTicks.offerClientRoutedMutation(
                owner.listener.player, operation, (runtime, region, island) -> {
                    if (connectionStays(owner)) continuation.run();
                });
        if (offer != AsyncIslandPlayerTicks.ClientRoutedOffer.NOT_OWNED) return true;
        return rejectedConnectionPublication(owner, "player");
    }

    /**
     * Appends work of a client packet that belongs to the connection (a chat message, a signed command
     * argument, a sign's text) to the listener's sticky Main FIFO. It runs for the player the listener has
     * by then, as vanilla's callback on the server's queue does.
     *
     * @return {@code true} when A5 owns the completion, including one whose connection left;
     *         {@code false} returns the body to the original vanilla execution path.
     */
    public static boolean enqueueListener(ContinuationOwner owner, String operation,
                                          Runnable continuation) {
        Objects.requireNonNull(continuation, "continuation");
        if (owner == null) return false;
        if (!connectionStays(owner)) return true;
        if (!connectionVenueActive(owner)) return false;
        boolean accepted = AsyncIslandPlayerTicks.enqueuePacket(
                new ListenerContinuationPacket(owner, normalized(operation), continuation),
                owner.listener);
        return accepted || rejectedConnectionPublication(owner, "listener");
    }

    /**
     * Appends a player/world/global/listener completion to the exact listener's
     * sticky Main FIFO. Publication is synchronous; execution remains ordered and
     * asynchronous with respect to the producer. The completion is cancelled if
     * its captured player lifetime ends before execution.
     *
     * @return {@code true} when A5 owns the completion, including a stale token;
     *         {@code false} returns the body to the original vanilla execution path.
     */
    public static boolean enqueueMain(ContinuationOwner owner, String operation,
                                      Runnable continuation) {
        Objects.requireNonNull(continuation, "continuation");
        if (owner == null) return false;
        if (!isCurrent(owner, owner.listener)) return true;
        if (disconnected(owner)) return true;
        if (!venueActive(owner)) return false;
        boolean accepted = AsyncIslandPlayerTicks.enqueuePacket(
                new MainContinuationPacket(owner, normalized(operation), continuation),
                owner.listener);
        if (accepted) return true;
        return rejectedPublication(owner, "Main");
    }

    /**
     * {@link #enqueueListener} for the second stage of a chat message ({@code tryHandleChat}): placed
     * like vanilla's {@code server.execute} at the packet's arrival, ahead of the packets that
     * arrived after it ({@link AsyncIslandPlayerTicks#enqueueChatStageTwo}).
     */
    public static boolean enqueueMainChatStageTwo(ContinuationOwner owner, String operation,
                                                  Runnable continuation) {
        Objects.requireNonNull(continuation, "continuation");
        if (owner == null) return false;
        if (!connectionStays(owner)) return true;
        if (!connectionVenueActive(owner)) return false;
        boolean accepted = AsyncIslandPlayerTicks.enqueueChatStageTwo(
                new ListenerContinuationPacket(owner, normalized(operation), continuation),
                owner.listener);
        return accepted || rejectedConnectionPublication(owner, "chat");
    }

    /**
     * Publishes the exact command marker in the listener FIFO before returning the
     * tagged task which must occupy vanilla's original global executor slot.
     *
     * <p>A null result means the marker was not retained (including a synchronous
     * disconnect/terminalization race) and the caller must use the untouched
     * vanilla {@code server.execute} path. Once a task is returned the command is
     * owned exactly once by A5: lifecycle changes may alter how the marker is
     * consumed, but may never discard its body.</p>
     */
    public static Runnable enqueueMainCommand(
            ContinuationOwner owner, String operation, Runnable continuation) {
        Objects.requireNonNull(continuation, "continuation");
        if (owner == null
                || !isCurrent(owner, owner.listener)
                || disconnected(owner)
                || !venueActive(owner)) {
            return null;
        }
        MainCommandContinuationPacket packet =
                new MainCommandContinuationPacket(owner, continuation);
        MainCommandTask task = new MainCommandTask(owner, packet);
        packet.bindTask(task);
        // The chat command's second stage: ahead of the packets that arrived after the command.
        boolean accepted = AsyncIslandPlayerTicks.enqueueChatStageTwo(
                packet, owner.listener);
        if (!accepted) {
            rejectedPublication(owner, "Main command");
            return null;
        }
        if (!AsyncIslandPlayerTicks.ownsQueuedMainCommand(
                owner.state, owner.listener, packet)) {
            if (!isCurrent(owner, owner.listener)
                    || disconnected(owner)
                    || !venueActive(owner)) {
                return null;
            }
            throw new IllegalStateException(
                    "A5 accepted a current Main command continuation without "
                            + "retaining its exact marker");
        }
        return task;
    }

    /**
     * Registers a guarded callback at its original vanilla asynchronous boundary.
     * An unowned Netty publisher is not a simulation body in the regional pool:
     * disabling A5 must not make vanilla executor/chain registration self-refuse
     * behind Main's exclusive turn. The eventual callback still needs its own
     * atomic body admission, including when a ready future executes it inline.
     * Registration failures and a concurrent selected failure remain fatal.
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

    /**
     * Wraps the signed-command chat task chainer so argument filtering/decorating
     * callbacks also re-enter the listener's Main FIFO.  The underlying chain still
     * establishes vanilla's completion order; only the eventual consumer's owner is
     * changed.
     */
    public static TaskChainer mainTaskChainer(ContinuationOwner owner,
                                              TaskChainer vanilla,
                                              String operation) {
        Objects.requireNonNull(vanilla, "vanilla");
        String label = normalized(operation);
        return new TaskChainer() {
            @Override
            public <T> void append(CompletableFuture<T> future,
                                   Consumer<T> consumer) {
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
    private static boolean rejectedPublication(ContinuationOwner owner,
                                               String lane) {
        if (!isCurrent(owner, owner.listener) || disconnected(owner)) return true;
        if (!venueActive(owner)) return false;
        throw new IllegalStateException(
                "A5 rejected a current active " + lane + " packet continuation");
    }

    private static boolean disconnected(ContinuationOwner owner) {
        synchronized (owner.state) {
            return owner.state.mainDisconnectPending
                    || owner.state.session.view().phase()
                    == IslandPlayerTurnSession.Phase.DISCONNECTED;
        }
    }

    private static String normalized(String operation) {
        return operation == null || operation.isBlank()
                ? "packet-continuation" : operation;
    }

    /** Exact in-process marker recognized by A5 before it removes a FIFO entry. */
    static boolean isMainCommandPacket(Packet<?> packet) {
        return packet instanceof MainCommandContinuationPacket;
    }

    /** Exact task-frame proof used by A5 to release one command marker. */
    static boolean exactMainCommandTaskActive(
            Packet<?> packet, ServerGamePacketListenerImpl listener) {
        MainCommandTaskFrame frame = MAIN_COMMAND_TASK.get();
        return frame != null
                && frame.packet == packet
                && frame.listener == listener
                && frame.task.baton.running();
    }

    /** Transfer the still-unentered exact body behind its current FIFO predecessor. */
    static void deferExactMainCommandTask(
            Packet<?> packet, ServerGamePacketListenerImpl listener) {
        MainCommandTaskFrame frame = MAIN_COMMAND_TASK.get();
        if (frame == null || frame.packet != packet || frame.listener != listener) {
            throw new IllegalStateException(
                    "A5 Main command deferral lost its exact running task");
        }
        frame.task.baton.deferRunning();
    }

    /** Close the baton only after the exact marker body returned successfully. */
    static void completeExactMainCommandTask(
            Packet<?> packet, ServerGamePacketListenerImpl listener) {
        MainCommandTaskFrame frame = MAIN_COMMAND_TASK.get();
        if (frame == null || frame.packet != packet || frame.listener != listener) {
            throw new IllegalStateException(
                    "A5 Main command completion lost its exact running task");
        }
        frame.task.baton.completeRunning();
    }

    /** Whether the exact continuation crossed its one irreversible body edge. */
    static boolean exactMainCommandBodyEntered(
            Packet<?> packet, ServerGamePacketListenerImpl listener) {
        MainCommandTaskFrame frame = MAIN_COMMAND_TASK.get();
        if (frame == null || frame.packet != packet || frame.listener != listener) {
            throw new IllegalStateException(
                    "A5 Main command body receipt lost its exact running task");
        }
        return frame.task.bodyEntered;
    }

    /**
     * Whether a command task of the same listener runs further up the stack than the exact running
     * task of {@code packet}: a managed block inside that task's body pumped this one. Such a task
     * waits until the outer one ended, like a task under a handler body of its listener.
     */
    static boolean exactMainCommandListenerTaskBelow(
            Packet<?> packet, ServerGamePacketListenerImpl listener) {
        MainCommandTaskFrame frame = MAIN_COMMAND_TASK.get();
        if (frame == null || frame.packet != packet || frame.listener != listener) {
            throw new IllegalStateException(
                    "A5 Main command stack read lost its exact running task");
        }
        return frame.listenerTaskBelow();
    }

    /** True only for a body which an earlier FIFO boundary has already deferred. */
    static boolean deferredExactMainCommand(Packet<?> packet,
                                            ServerGamePacketListenerImpl listener) {
        if (!(packet instanceof MainCommandContinuationPacket command)
                || command.owner.listener != listener) {
            return false;
        }
        MainCommandTask task = command.task;
        return task != null && task.baton.deferred();
    }

    /**
     * Reserve and publish one later physical-Main slot for a deferred, unentered
     * command body. The DEFERRED -> QUEUED CAS precedes publication, so two
     * predecessor completions cannot manufacture duplicate command tasks. A failed
     * schedule deliberately leaves QUEUED behind W; it is never reset/retried.
     */
    static void scheduleDeferredExactMainCommand(
            Packet<?> packet, ServerGamePacketListenerImpl listener) {
        if (!(packet instanceof MainCommandContinuationPacket command)
                || command.owner.listener != listener || command.task == null) {
            throw new IllegalStateException(
                    "A5 deferred Main command lost its packet/task identity");
        }
        command.task.scheduleDeferred();
    }

    /** Unknown-to-the-vanilla-policy in-process packet; exact lookup => MAIN_FIFO. */
    private record MainContinuationPacket(ContinuationOwner owner, String operation,
                                          Runnable continuation)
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

    /** {@link MainContinuationPacket} for work of the connection: any life of its player runs it. */
    private record ListenerContinuationPacket(ContinuationOwner owner, String operation,
                                              Runnable continuation)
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

    private record ChatSessionPublicationPacket(ChatSessionOwner owner,
                                                 Runnable continuation)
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

    /** Separate fail-closed marker which can only be consumed by its tagged task. */
    private static final class MainCommandContinuationPacket
            implements Packet<ServerGamePacketListenerImpl>, InProcessListenerPacket {
        private final ContinuationOwner owner;
        private final Runnable continuation;
        private volatile MainCommandTask task;

        private MainCommandContinuationPacket(
                ContinuationOwner owner, Runnable continuation) {
            this.owner = owner;
            this.continuation = continuation;
        }

        private void bindTask(MainCommandTask candidate) {
            if (candidate == null || task != null) {
                throw new IllegalStateException(
                        "A5 Main command packet task was bound more than once");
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
                throw new IllegalStateException(
                        "A5 Main command marker escaped its exact tagged task");
            }
            MainCommandTaskFrame frame = MAIN_COMMAND_TASK.get();
            frame.task.markBodyEntered();
            if (frame.cleanFence) {
                PlayerCommandFenceScope.runCleanMainTask(
                        frame.task.server, listener, this, continuation);
            } else {
                continuation.run();
            }
        }
    }

    /** MC-free exact-once state machine for the unentered command body baton. */
    static final class MainCommandBaton {
        static final int NEW = 0;
        static final int RUNNING = 1;
        static final int DEFERRED = 2;
        static final int QUEUED = 3;
        static final int COMPLETE = 4;

        private final AtomicInteger phase = new AtomicInteger(NEW);

        void beginRun() {
            int observed = phase.get();
            if ((observed != NEW && observed != QUEUED)
                    || !phase.compareAndSet(observed, RUNNING)) {
                throw new IllegalStateException(
                        "A5 Main command task entered from baton phase " + phase.get());
            }
        }

        void deferRunning() {
            if (!phase.compareAndSet(RUNNING, DEFERRED)) {
                throw new IllegalStateException(
                        "A5 Main command deferral lost its running baton");
            }
        }

        void reserveDeferredSchedule() {
            if (!phase.compareAndSet(DEFERRED, QUEUED)) {
                throw new IllegalStateException(
                        "A5 Main command schedule lost its deferred baton");
            }
        }

        void completeRunning() {
            if (!phase.compareAndSet(RUNNING, COMPLETE)) {
                throw new IllegalStateException(
                        "A5 Main command completion lost its running baton");
            }
        }

        boolean running() {
            return phase.get() == RUNNING;
        }

        boolean deferred() {
            return phase.get() == DEFERRED;
        }
    }

    /** One exact Main controller for the marker published at tryHandleChat. */
    private static final class MainCommandTask implements Runnable {
        private final ContinuationOwner owner;
        private final MainCommandContinuationPacket packet;
        private final MinecraftServer server;
        private final MainCommandBaton baton = new MainCommandBaton();
        private boolean bodyEntered;

        private MainCommandTask(ContinuationOwner owner,
                                MainCommandContinuationPacket packet) {
            this.owner = owner;
            this.packet = packet;
            this.server = Objects.requireNonNull(
                    owner.level.getServer(), "command server");
        }

        /**
         * Vanilla runs this task in its {@code server.execute} slot, and a managed block on Main
         * (a respawn waiting for its spawn chunk, {@code /reload}) runs any queued server task,
         * another player's command included, also inside a running command or inside a packet
         * handler. Such a task may therefore start while another command task runs further up
         * the stack: its frame is pushed over the outer one and the outer frame is current again
         * once it returns. Every frame reader is bound to its own packet and listener, so an
         * outer task never reads this task's frame and this task never reads an outer one. A
         * nested task is never a clean root ({@code cleanFence}); a command of the same listener
         * only waits ({@link AsyncIslandPlayerTicks#drainExactMainCommand}) and runs after the
         * outer task, in its listener's order.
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
            MainCommandTaskFrame frame =
                    new MainCommandTaskFrame(packet, owner.listener, this,
                            outer == null
                                    && RconCommandFenceScope.exactMonitorFreeMainTask(server),
                            outer);
            MAIN_COMMAND_TASK.set(frame);
            Throwable failure = null;
            try {
                AsyncIslandPlayerTicks.drainExactMainCommand(
                        owner.state, owner.listener, packet, server);
                if (baton.running()) {
                    throw new IllegalStateException(
                            "A5 Main command task returned without completing or deferring");
                }
                if (frame.listenerTaskBelow() && !baton.deferred()) {
                    throw new IllegalStateException(
                            "A5 Main command task ran inside a command task of its listener");
                }
            } catch (Throwable t) {
                failure = t;
            }
            // Every nested task puts back the frame it found, so this task's frame is on top again
            // when its drain returns, also after a failure. Any other top frame means a nested task
            // left its frame behind: restore the outer frame and fail loud instead of dropping it.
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
                throw new IllegalStateException(
                        "A5 Main command continuation body entered more than once");
            }
            bodyEntered = true;
        }
    }

    /** {@code outer}: the frame of the command task this one runs inside, or null. */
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
