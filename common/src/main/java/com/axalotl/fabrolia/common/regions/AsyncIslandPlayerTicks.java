package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.config.FabroliaConfig;
import com.axalotl.fabrolia.common.mixin.network.PacketProcessorAccessor;
import com.axalotl.fabrolia.common.mixin.network.ServerCommonPacketListenerAccessor;
import com.axalotl.fabrolia.common.parallelised.utils.PearlOwnerSessionAccess;
import net.minecraft.CrashReport;
import net.minecraft.ReportedException;
import net.minecraft.core.BlockPos;
import net.minecraft.network.Connection;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.network.PacketListener;
import net.minecraft.network.PacketProcessor;
import net.minecraft.network.PacketSendListener;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.PacketType;
import net.minecraft.network.protocol.PacketUtils;
import net.minecraft.network.protocol.common.ClientboundDisconnectPacket;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ServerboundAcceptTeleportationPacket;
import net.minecraft.network.protocol.game.ServerboundClientTickEndPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundMoveVehiclePacket;
import net.minecraft.network.protocol.game.ServerboundPaddleBoatPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerInputPacket;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.RunningOnDifferentThreadException;
import net.minecraft.server.TickTask;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerConnectionListener;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.PortalProcessor;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.NetherPortalBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.portal.TeleportTransition;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;

/**
 * A5: player simulation owned by an autonomous async island ({@link RegionalPlayerEntityTicksV2} holds the runtime
 * gate).
 * Each supported player's turn claims the session and packet FIFO tail, replays packets and the guarded entity consumer
 * at its region ordinal, and runs the real listener's {@code tick()} after the island BE phase (Carpet fakes already
 * run
 * {@code doTick} in their entity consumer and have no late half). {@link IslandPlayerTurnSession} is the linearization
 * authority; once an island body enters, it may be contained but is never retried on Main.
 */
public final class AsyncIslandPlayerTicks {

    private static final Logger LOGGER = LoggerFactory.getLogger("Fabrolia-A5-Players");
    private static final String CARPET_FAKE = "carpet.patches.EntityPlayerMPFake";

    private static final ThreadLocal<TurnContext> TURN = new ThreadLocal<>();
    private static final ThreadLocal<TurnContext> PACKET_REPLAY = new ThreadLocal<>();

    private static final PacketType<RoutedMutationPacket> ROUTED_MUTATION_TYPE = new PacketType<>(
            PacketFlow.SERVERBOUND, Identifier.fromNamespaceAndPath("fabrolia", "a5_routed_player_mutation"));

    private static final LongAdder REAL_EARLY = new LongAdder();
    private static final LongAdder REAL_LATE = new LongAdder();
    private static final LongAdder CARPET_COMBINED = new LongAdder();
    private static final LongAdder PACKETS_QUEUED = new LongAdder();
    private static final LongAdder PACKETS_REPLAYED = new LongAdder();
    private static final LongAdder MAIN_FALLBACKS = new LongAdder();
    /** Lifecycle handoffs that owed the current tick, deduped E bodies, and queued owed listener ticks. */
    static final LongAdder HANDOFF_OWED_TICKS = new LongAdder();
    static final LongAdder HANDOFF_OWED_DEDUPES = new LongAdder();
    static final LongAdder HANDOFF_OWED_LISTENERS = new LongAdder();
    /**
     * Main connection tick found a player in a Main handoff whose island had not run its listener tick and nothing owed
     * it.
     */
    static final LongAdder HANDOFF_LISTENER_SKIPS = new LongAdder();
    /** Skipped listener ticks queued at once behind a pending Main entity body of the same tick. */
    static final LongAdder HANDOFF_SKIP_QUEUED = new LongAdder();
    /** Main handoffs landed at the post-tick boundary for a waiting listener tick, and misses. */
    static final LongAdder LANDED_SKIP_HANDOFFS = new LongAdder();
    static final LongAdder LANDED_SKIP_HANDOFFS_BEFORE_WAIT = new LongAdder();
    static final LongAdder SKIP_HANDOFF_MISSES = new LongAdder();
    /** Main reached an accepted handoff continuation while a lifecycle body of its player ran. */
    static final LongAdder HANDOFF_BODY_WAITS = new LongAdder();
    /**
     * Mirror vanilla's connection-loop open-channel checks around listener ticks that run outside the loop:
     * skip if already closed, drop in the same tick if closed during the tick, and treat a still-open channel
     * as open through this tick's connection loop. Switch: {@code -Dfabrolia.d12.closedListener=false}.
     */
    static final boolean CLOSED_LISTENER_SKIP =
            Boolean.parseBoolean(System.getProperty("fabrolia.d12.closedListener", "true"));
    static final LongAdder CLOSED_LISTENER_SKIPS = new LongAdder();
    static final LongAdder CLOSED_LISTENER_DEFERRALS = new LongAdder();
    static final LongAdder DISCONNECTS_AFTER_ISLAND_LISTENER = new LongAdder();
    static final LongAdder CLOSED_LISTENER_CLOSED_DURING = new LongAdder();
    static final LongAdder CLOSED_LISTENER_AFTER_LOOP = new LongAdder();
    /** Closed connections dropped by Main's connection loop, by the player's turn state for this tick. */
    static final LongAdder CLOSED_LOOP_DROPS_NO_ISLAND = new LongAdder();
    static final LongAdder CLOSED_LOOP_DROPS_TURN_DONE = new LongAdder();
    static final LongAdder CLOSED_LOOP_DROPS_UNIT_DONE = new LongAdder();
    static final LongAdder CLOSED_LOOP_DROPS_UNIT_OPEN = new LongAdder();
    static final LongAdder CLOSED_TURN_WAITS = new LongAdder();
    static final LongAdder CLOSED_TURN_WAIT_NANOS = new LongAdder();
    static final AtomicLong CLOSED_TURN_WAIT_MAX_NANOS = new AtomicLong();
    static final LongAdder CLOSED_TURN_TIMEOUTS = new LongAdder();
    static final LongAdder CLOSED_TURN_LAGGING = new LongAdder();
    static final LongAdder CLOSED_TURN_SKIPS = new LongAdder();
    static final LongAdder CUT_TURN_STALE = new LongAdder();
    static final LongAdder CUT_TURN_UNRECORDED = new LongAdder();
    static volatile String lastSkipLoss = "-";
    static final LongAdder CUT_LISTENER_SKIPS = new LongAdder();
    static final LongAdder VENUE_LISTENER_SKIPS = new LongAdder();
    static final LongAdder VENUE_MAIN_BODY_LISTENERS = new LongAdder();
    static final LongAdder DIRECT_LISTENER_NETHER_QUEUED = new LongAdder();
    static final LongAdder CHAT_STAGE_TWO_AT_HEAD = new LongAdder();
    /** Command tasks pumped by an active body of the same listener further up the stack and deferred. */
    static final LongAdder NESTED_COMMAND_DEFERRALS = new LongAdder();
    /** Main ingress handlers / command tasks started under the same listener's Main lease (invariant: stays 0). */
    static final LongAdder OWN_LEASE_INGRESS_HANDLERS = new LongAdder();
    static final LongAdder OWN_LEASE_COMMAND_TASKS = new LongAdder();
    static final LongAdder OWN_LEASE_WAITS = new LongAdder();
    static final LongAdder CUT_MAIN_BODY_LISTENERS = new LongAdder();
    /** Outcomes for listener ticks left to the player's island by Main's connection tick. */
    static final LongAdder SKIP_ISLAND_RAN = new LongAdder();
    static final LongAdder SKIP_RECOVERED = new LongAdder();
    static final LongAdder SKIP_LOST = new LongAdder();
    static final LongAdder SKIP_WAITS = new LongAdder();
    static final LongAdder SKIP_WAIT_NANOS = new LongAdder();
    static final AtomicLong SKIP_WAIT_MAX_NANOS = new AtomicLong();
    static final LongAdder SKIP_TIMEOUTS = new LongAdder();
    /**
     * Ledger for {@link PlayerState#lateSkips}: timeout + unitEnded + sweep + overwrite =
     * islandRan + recovered + lost + abandoned + open.
     */
    static final LongAdder SKIP_LATE_TIMEOUT = new LongAdder();
    static final LongAdder SKIP_LATE_UNIT_ENDED = new LongAdder();
    static final LongAdder SKIP_LATE_SWEEP = new LongAdder();
    static final LongAdder SKIP_LATE_OVERWRITE = new LongAdder();
    static final LongAdder SKIP_LATE_ISLAND_RAN = new LongAdder();
    static final LongAdder SKIP_LATE_RECOVERED = new LongAdder();
    static final AtomicLong SKIP_LATE_MAX_TICKS = new AtomicLong();
    static final LongAdder SKIP_LATE_ABANDONED = new LongAdder();
    static final LongAdder SKIP_LATE_OPEN = new LongAdder();
    static final LongAdder HANDOFF_LISTENER_STALE = new LongAdder();
    static final LongAdder LANDED_HANDOFFS = new LongAdder();
    static final LongAdder LANDED_CUT_TURNS = new LongAdder();
    static final LongAdder CUT_TURN_MISSES = new LongAdder();
    static final LongAdder LANDED_INGRESS = new LongAdder();
    static final LongAdder MAIN_LISTENER_QUEUED = new LongAdder();
    private static final LongAdder TERMINAL_PRE_BODY_CANCELLATIONS = new LongAdder();
    private static final LongAdder REPLACEMENT_PRE_BODY_CANCELLATIONS = new LongAdder();
    private static final LongAdder POST_PHYSICS_HANDOFFS = new LongAdder();
    private static final LongAdder FAILURES = new LongAdder();
    private static final int MAX_ROUTED_MUTATIONS = 4_096;

    /**
     * Per-player cap on client-driven packet continuations (e.g. book edits) so a client burst
     * drops excess entries rather than hitting {@link #MAX_ROUTED_MUTATIONS} and fail-stopping the server.
     */
    static final int MAX_CLIENT_ROUTED_MUTATIONS = 256;

    public enum ClientRoutedOffer {
        ACCEPTED,
        /** A5 does not own this listener; caller keeps the vanilla path. */
        NOT_OWNED,
        /** Listener is disconnecting or exceeded {@link #MAX_CLIENT_ROUTED_MUTATIONS}. */
        DROPPED
    }

    private enum ReplayDisposition {
        CONTINUE_ENTITY,
        LIFECYCLE_HANDOFF,
        PACKET_HANDOFF,
        DISCONNECT
    }

    /** Bounded without coalescing: overflow fail-stops before publication rather than skipping a vanilla body. */
    private static final int MAX_OWED_MAIN_ENTITY_ORDINALS = 4_096;

    /** Accepted in-process control work may never disappear as a protocol disconnect. */
    private static final class AcceptedRoutedMutationLoss extends IllegalStateException {
        private AcceptedRoutedMutationLoss(int count) {
            super("A5 disconnect discarded " + count
                    + " accepted routed player mutation(s) before commit");
        }
    }

    private AsyncIslandPlayerTicks() {}

    /**
     * Per-listener ownership state, retained across respawn and Carpet shadow replacement.
     * Non-volatile fields and {@code mainIngress*} are guarded by this monitor.
     */
    public static final class PlayerState {
        final IslandPlayerTurnSession<InboundPacket> session = new IslandPlayerTurnSession<>();
        final AtomicLong nextSessionEpoch = new AtomicLong(1L);
        final ArrayDeque<InboundPacket> mainIngress = new ArrayDeque<>();
        /** Command identities retained in FIFO order after terminal clear. */
        final ArrayDeque<Packet<?>> terminalMainCommands = new ArrayDeque<>();
        final ConcurrentLinkedQueue<PredictedBlockChange> predictedBlockChanges = new ConcurrentLinkedQueue<>();
        ServerGamePacketListenerImpl listenerGate;
        NetherPortalPlayerAccess.PlayerReservation netherReservation;
        ServerGamePacketListenerImpl terminalDisconnectListener;
        ServerPlayer terminalDisconnectPlayer;
        boolean mainIngressScheduled;
        boolean mainIngressHandlerActive;
        /** Unentered interaction held ahead of later decoded packets. */
        InboundPacket mainInteractionPacket;
        boolean mainEntityFallbackPending;
        boolean mainEntityFallbackAdmitted;
        InboundPacket activeMainEntityFallback;
        int owedMainEntityOrdinals;
        long nextMainEntityOrdinal = 1L;
        /**
         * Written under this monitor; volatile so island turns can fail-fast without
         * taking the monitor and inverting ownership edges.
         */
        volatile boolean mainDisconnectPending;
        /** Teardown callback retained behind a real player's late slot. */
        DeferredPhysicalDisconnect deferredPhysicalDisconnect;
        /** Live from early completion through the late slot (including any Main replay). */
        PendingLate pendingRealLate;
        int mainExecutionLeases;
        /**
         * A Main ingress drain or command task pumped by a managed block inside the listener's own
         * direct Main body waits here until the last lease ends ({@link #resumeAfterOwnMainLeaseLocked}).
         */
        boolean mainIngressLeaseParked;
        int routedIngressCount;
        long nextRoutedSequence = 1L;
        long causalRoutedCutoff;
        int lastIslandListenerServerTick = Integer.MIN_VALUE;
        ServerPlayer lastIslandListenerPlayer;
        /** Server tick through whose connection loop the channel counts as open after an outside-loop listener tick. */
        int connectedThroughTick = Integer.MIN_VALUE;
        ServerPlayer connectedThroughPlayer;
        /** Last server tick / unit tick of a listener turn outside the connection loop. */
        int listenerTurnTick = Integer.MIN_VALUE;
        long listenerTurnL = NO_UNIT_TICK;
        ServerPlayer listenerTurnPlayer;
        /** An outside-loop turn can still owe an earlier tick after Main has reached another connection loop. */
        final RecentTicks earlierLoopOpens = new RecentTicks();
        int loopOpenTick = Integer.MIN_VALUE;
        long loopOpenL = NO_UNIT_TICK;
        ServerPlayer loopOpenPlayer;
        ServerGamePacketListenerImpl loopOpenListener;
        /** Packet sequence cutoff taken at the head of unit {@link #headToken} of {@link #headOwner}. */
        IslandPlayerTurnSession.OwnerStamp headOwner;
        long headToken;
        long headCutoff;
        long headL = NO_UNIT_TICK;
        /** Open-channel receipt pinned to the head's player, listener and logical tick. */
        boolean headOpenedAtMainLoop;
        volatile IslandRegistry.PIsland listedIsland;
        volatile boolean eligible;
        volatile long petDemandUntil = Long.MIN_VALUE;
        volatile RegionScheduler.PetMiss petMiss;
        final TrackingPublicationBinding<IslandTrackedEntityAccess, IslandRegistry.PIsland>
                trackingPublication = new TrackingPublicationBinding<>();
        /** Topology-gap tracker continuation owned by the current Main handoff. */
        TrackingTopologyGap trackingTopologyGap;
        volatile boolean lifecycleInvalidated;
        /** Audited wrapper mutation with an expected lifecycle-epoch advance. */
        volatile boolean auditedLifecycleMutationPending;
        /** Terminal subset of audited lifecycle mutations; never a topology fallback. */
        volatile boolean hardLifecycleExitPending;
        /** Post-bump epoch authorized only by the {@code ServerPlayer.die} wrapper. */
        volatile long deathLateLifecycleEpoch = -1L;
        /**
         * Wrapper-body depth; a lifecycle closer is held in {@link #pendingLifecycleHandoff}
         * until depth hits zero without failure, else cancelled and rolled back.
         */
        volatile int lifecycleMutationBodyDepth;
        Throwable lifecycleMutationFailure;
        MainHandoffContinuation pendingLifecycleHandoff;
        /** Accepted closer whose task ran during an active lifecycle body; requeued at depth zero. */
        MainHandoffContinuation parkedCloser;
        volatile boolean fallbackEntityAfterHandoff;
        /** Game tick of this player's last island late turn. */
        volatile long lastIslandTurnL = Long.MIN_VALUE;
        /** Source's served ordinal and the Main tick in which it entered. */
        long handoffSourceL = Long.MIN_VALUE;
        long handoffSourceMainL = Long.MIN_VALUE;
        /** Handoff published in unit {@link #cutTurnL} for a packet prefix; landed before connections. */
        MainHandoffContinuation cutTurnCloser;
        long cutTurnL = Long.MIN_VALUE;
        /** Last directly published handoff continuation, cleared once it finishes. */
        MainHandoffContinuation publishedCloser;
        /** Main tick whose E ordinal and listener tick a lifecycle handoff owes ({@code Long.MIN_VALUE}: none). */
        long owedHandoffEntityL = Long.MIN_VALUE;
        long owedHandoffListenerL = Long.MIN_VALUE;
        MainIngressTask queuedIngressTask;
        /** Tick whose listener tick Main's connection tick left to the island ({@code Long.MIN_VALUE}: none). */
        long connSkippedL = Long.MIN_VALUE;
        Runnable connSkippedBody;
        ServerGamePacketListenerImpl connSkippedListener;
        /** Tick of the last queued Main entity ordinal. */
        long lastEntityOrdinalL = Long.MIN_VALUE;
        /** Main tick whose listener tick was queued behind a pending entity body during a handoff. */
        long handoffQueuedL = Long.MIN_VALUE;
        /** Skipped listener ticks whose wait ended unresolved; kept armed until island run, Main E, or loss. */
        ArrayDeque<LateSkip> lateSkips;
        /** Main ticks whose connection tick left the listener tick to the island, until the island runs it. */
        final RecentTicks islandListeners = new RecentTicks();
        Runnable islandListenerBody;
        ServerGamePacketListenerImpl islandListener;
        /** Turn an island cut, until Main queues the owed entity body. */
        CutTurn cutTurn;
        /**
         * Queued entity body for a cut turn and the player's tickCount at the cut (adjusted for intervening bodies).
         */
        InboundPacket cutTurnOrdinal;
        int cutTurnTickCount;
        int ordinalTickCount;
        /** Ticks whose entity body Main ran without an ordinal ({@link #noteMainEntityBody}). */
        final RecentTicks mainBodies = new RecentTicks();
        /** Ticks whose listener tick Main's connection tick ran or queued itself. */
        final RecentTicks mainListeners = new RecentTicks();
    }

    /** An island handed {@code player} to Main in unit {@code l}, before the player's turn of that tick. */
    private record CutTurn(long l, ServerPlayer player, int tickCount) {}

    /** A skipped listener tick of tick {@code l} kept past its wait. */
    private record LateSkip(long l, Runnable body, ServerGamePacketListenerImpl listener,
                            IslandRegistry.PIsland venue, String cause) {}

    /**
     * Task identity under {@code PlayerState} arbitrates between the server queue, early landing,
     * and island admission. Once Main takes it, {@code mainIngressScheduled} stays closed through the drain.
     */
    private static final class MainIngressTask implements Runnable {
        private final PlayerState state;
        private final ServerGamePacketListenerImpl listener;

        private MainIngressTask(PlayerState state, ServerGamePacketListenerImpl listener) {
            this.state = state;
            this.listener = listener;
        }

        @Override
        public void run() {
            synchronized (state) {
                if (state.queuedIngressTask != this) return;
                state.queuedIngressTask = null;
            }
            runFailStopMainTask(() -> drainMainIngress(state, listener));
        }
    }

    /** Lifecycle handoff batches owing Main's current tick. Physical Main only. */
    private static final ArrayDeque<LifecycleHandoffBatch> OWED_BATCHES = new ArrayDeque<>();

    private enum TrackingPublicationDisposition {
        NONE,
        OWED,
        SUPPRESSED
    }

    /**
     * Self-tracker obligation transferred with an island-to-Main close.
     * Installed under tracker -> PlayerState and consumed only after that session publishes MAIN.
     */
    static final class TrackingTopologyGap {
        private final PlayerState state;
        private final ServerPlayer player;
        private final ServerGamePacketListenerImpl listener;
        private final IslandTrackedEntityAccess tracker;
        private final long sessionEpoch;
        /** Monotonic: lifecycle invalidation may move NONE/OWED to SUPPRESSED, never back. */
        private TrackingPublicationDisposition publicationDisposition;

        private TrackingTopologyGap(
                PlayerState state, ServerPlayer player, ServerGamePacketListenerImpl listener,
                IslandTrackedEntityAccess tracker, long sessionEpoch,
                TrackingPublicationDisposition publicationDisposition) {
            this.state = state;
            this.player = player;
            this.listener = listener;
            this.tracker = tracker;
            this.sessionEpoch = sessionEpoch;
            this.publicationDisposition = publicationDisposition;
        }

        ServerPlayer player() {
            return player;
        }

        IslandTrackedEntityAccess tracker() {
            return tracker;
        }
    }

    /**
     * One listener-lifetime FIFO for packets, entity ordinals,
     * and owed Main listener ticks. Separate queues cannot preserve
     * {@code P0,E1,L1,P1,E2,L2,P2} while an earlier entry is in flight.
     */
    record InboundPacket(Packet<?> packet, PacketListener listener,
                         long routedSequence, boolean entityOrdinal,
                         ServerPlayer fallbackPlayer, long fallbackOrdinal,
                         Runnable listenerTick, long arrival) {
        /** Arrival number over all connections: vanilla queues their packets in one line. */
        private static final AtomicLong ARRIVALS = new AtomicLong();

        InboundPacket(Packet<?> packet, PacketListener listener) {
            this(packet, listener, 0L);
        }

        InboundPacket(Packet<?> packet, PacketListener listener, long routedSequence) {
            this(packet, listener, routedSequence, false, null, 0L, null, ARRIVALS.incrementAndGet());
        }

        static InboundPacket entityOrdinal(ServerGamePacketListenerImpl listener, ServerPlayer player, long ordinal) {
            return new InboundPacket(null, listener, 0L, true, Objects.requireNonNull(player, "player"), ordinal, null, 0L);
        }

        static InboundPacket listenerTick(ServerGamePacketListenerImpl listener, Runnable body) {
            return new InboundPacket(null, listener, 0L, false, null, 0L, Objects.requireNonNull(body, "body"), 0L);
        }

        InboundPacket {
            Objects.requireNonNull(listener, "listener");
            if (entityOrdinal) {
                if (packet != null || routedSequence != 0L || fallbackPlayer == null
                        || fallbackOrdinal <= 0L || listenerTick != null) {
                    throw new IllegalArgumentException("invalid A5 Main entity-ordinal envelope");
                }
            } else if (listenerTick != null) {
                if (packet != null || routedSequence != 0L || fallbackPlayer != null || fallbackOrdinal != 0L) {
                    throw new IllegalArgumentException("invalid A5 Main listener-tick envelope");
                }
            } else if (packet == null || fallbackPlayer != null || fallbackOrdinal != 0L) {
                throw new IllegalArgumentException("invalid A5 packet envelope");
            }
        }

        boolean isRoutedMutation() {
            return !entityOrdinal && routedSequence != 0L;
        }
    }

    /** Optional-mod mutation committed on physical Main through the listener FIFO; owner args are null. */
    @FunctionalInterface
    public interface RoutedPlayerMutation {
        void run(RegionizedServer runtime, Region region, IslandRegistry.PIsland island);
    }

    /**
     * In-process only; routed to Main. Non-connection mutations target {@code expectedPlayer}; {@code ofConnection}
     * targets the listener's current player.
     */
    private record RoutedMutationPacket(PlayerState expectedState, ServerPlayer expectedPlayer, String operation,
                                        RoutedPlayerMutation mutation, boolean ofConnection)
            implements Packet<ServerGamePacketListenerImpl>, InProcessListenerPacket {

        @Override
        public PacketType<? extends Packet<ServerGamePacketListenerImpl>> type() {
            return ROUTED_MUTATION_TYPE;
        }

        @Override
        public void handle(ServerGamePacketListenerImpl listener) {
            synchronized (expectedState) {
                if (expectedState.listenerGate != listener
                        || expectedState.session.view().phase() != IslandPlayerTurnSession.Phase.MAIN
                        || !expectedState.mainIngressScheduled || !expectedState.mainIngressHandlerActive) {
                    throw new IllegalStateException(
                            "A5 routed player mutation '" + operation + "' lost its exact Main listener session");
                }
            }
            run(listener);
        }

        /** Physical Main. Runs on a dead player as in vanilla; dropped after respawn replaces the player object. */
        private void run(ServerGamePacketListenerImpl listener) {
            if (!ofConnection && (listener.player != expectedPlayer || expectedPlayer.connection != listener)) {
                LOGGER.debug("Dropped '{}' for {}, who respawned in the meantime",
                        operation, expectedPlayer.getScoreboardName());
                return;
            }
            runFencedRoutedMutation(operation, mutation);
        }
    }

    /**
     * Runs a rare physical-Main mutation under an all-island quiescence fence. Workers must enqueue via the listener
     * FIFO to avoid deadlocking the fence.
     */
    public static void runFencedMainMutation(String operation, Runnable mutation) {
        Objects.requireNonNull(mutation, "mutation");
        MinecraftServer physicalOwner = ParallelProcessor.getServer();
        if (physicalOwner != null && !RegionalPlayerEntityTicksV2.isPhysicalServerThread(physicalOwner)) {
            throw new IllegalStateException("fenced Main mutation '" + operation + "' entered off physical Main");
        }
        runFencedRoutedMutation(operation, (runtime, region, island) -> mutation.run());
    }

    /** Re-establishes the all-island mutation fence when a routed FIFO mutation executes on physical Main. */
    private static void runFencedRoutedMutation(String operation, RoutedPlayerMutation mutation) {
        boolean asyncLive = IslandCommands.requiresMainFence();
        // Preserve caller-specific handling of another mod's exception (packet handler reports; Main entity tick
        // crashes).
        VanillaOutcome<Void> outcome = new VanillaOutcome<>();
        Runnable body = () -> outcome.run(() -> mutation.run(null, null, null));
        HandedOver.Waiting waiting = asyncLive ? HandedOver.beforeFence(body) : null;
        boolean tookFence;
        try {
            tookFence = asyncLive && IslandCommands.quiesceAllExcept(null);
        } finally {
            if (waiting != null) waiting.ends();
        }
        if (tookFence) MainFallbackStats.FENCES.increment(operation);
        if (asyncLive && !tookFence && !IslandCommands.fenceWindowHeld()) {
            throw new IllegalStateException(
                    "A5 routed player mutation '" + operation + "' could not establish its Main world fence");
        }
        Throwable failure = null;
        try {
            RegionScheduler.runSuccessBodyIfHealthy(waiting == null ? body : waiting::runOnce);
        } catch (Throwable thrown) {
            // Select W before releasing the fence.
            failure = publishFatalFailure(thrown);
        }
        if (tookFence) {
            failure = IslandCommands.releaseAllExcept(failure);
        }
        if (failure == null) {
            try {
                RegionScheduler.commitSuccessIfHealthy(() -> {});
            } catch (Throwable peerFailure) {
                failure = publishFatalFailure(peerFailure);
            }
        }
        if (failure != null) FailStops.rethrow(publishFatalFailure(failure));
        outcome.get();
    }

    /** Linearizes a physical-Main listener/command body against island attach. */
    private static final class MainExecutionLease {
        private final PlayerState state;
        private final boolean runOriginal;
        private boolean finished;

        private MainExecutionLease(PlayerState state, boolean runOriginal) {
            this.state = state;
            this.runOriginal = runOriginal;
        }

        public Throwable finish(Throwable primary) {
            if (finished) {
                return FailStops.mergeFailure(primary, new IllegalStateException("A5 Main execution lease finished twice"));
            }
            finished = true;
            if (!runOriginal || state == null) return primary;
            ServerGamePacketListenerImpl commandListener = null;
            synchronized (state) {
                if (state.mainExecutionLeases <= 0) {
                    return publishFatalFailure(FailStops.mergeFailure(primary,
                            new IllegalStateException("A5 Main execution lease accounting underflow")));
                }
                state.mainExecutionLeases--;
                if (state.mainExecutionLeases == 0 && state.mainIngressLeaseParked) {
                    state.mainIngressLeaseParked = false;
                    if (primary == null) {
                        // Arm parked work inside the same lock cut as the last lease release.
                        try {
                            commandListener = resumeAfterOwnMainLeaseLocked(state);
                        } catch (Throwable resumeFailure) {
                            return publishFatalFailure(FailStops.mergeFailure(primary, resumeFailure));
                        }
                    }
                }
            }
            if (commandListener != null) {
                try {
                    scheduleFirstDeferredMainCommand(state, commandListener);
                } catch (Throwable resumeFailure) {
                    return publishFatalFailure(FailStops.mergeFailure(primary, resumeFailure));
                }
            }
            return primary;
        }

        /** Runs the Main listener body under this lease; selects W before releasing it. */
        public void execute(Runnable body) {
            Objects.requireNonNull(body, "body");
            Throwable failure = null;
            if (runOriginal) {
                try {
                    RegionScheduler.runSuccessBodyIfHealthy(body);
                } catch (Throwable thrown) {
                    failure = state == null ? thrown : publishFatalFailure(thrown);
                }
            }
            try {
                failure = finish(failure);
            } catch (Throwable cleanup) {
                failure = FailStops.mergeFailure(failure, cleanup);
            }
            if (failure == null) {
                try {
                    RegionScheduler.commitSuccessIfHealthy(() -> {});
                } catch (Throwable peerFailure) {
                    failure = state == null ? peerFailure : publishFatalFailure(peerFailure);
                }
            }
            if (failure != null) {
                FailStops.rethrow(state == null ? failure : publishFatalFailure(failure));
            }
        }
    }

    /** Ownership of the complete physical-Main disconnect callback. */
    public static final class MainDisconnectScope implements AutoCloseable {
        private final PlayerState state;
        private final ServerGamePacketListenerImpl listener;
        private boolean releaseGlobalFence;
        private boolean terminalizationArmed;
        private boolean skipBody;
        private boolean closed;

        private MainDisconnectScope(PlayerState state, ServerGamePacketListenerImpl listener) {
            this.state = state;
            this.listener = listener;
        }

        /** Selects an entered disconnect-body failure before terminalizing this scope. */
        public void execute(Runnable body) {
            Objects.requireNonNull(body, "body");
            Throwable failure = null;
            try {
                if (terminalizationArmed) runRoutedBeforeDisconnect(state, listener);
                if (!skipBody) RegionScheduler.runSuccessBodyIfHealthy(body);
            } catch (Throwable thrown) {
                failure = state == null ? thrown : publishFatalFailure(thrown);
            }
            try {
                close();
            } catch (Throwable cleanup) {
                failure = FailStops.mergeFailure(failure, cleanup);
            }
            if (failure == null) {
                try {
                    RegionScheduler.commitSuccessIfHealthy(() -> {});
                } catch (Throwable peerFailure) {
                    failure = state == null ? peerFailure : publishFatalFailure(peerFailure);
                }
            }
            if (failure != null) {
                FailStops.rethrow(state == null ? failure : publishFatalFailure(failure));
            }
        }

        @Override
        public void close() {
            if (closed) throw new IllegalStateException("A5 Main disconnect scope closed twice");
            closed = true;
            Throwable failure = null;
            if (terminalizationArmed) {
                try {
                    finishPhysicalMainDisconnect(state, listener);
                } catch (Throwable terminalFailure) {
                    // Preserve terminalFailure as W, release every island, then rethrow W.
                    failure = state == null ? terminalFailure : publishFatalFailure(terminalFailure);
                }
            }
            if (releaseGlobalFence) {
                failure = IslandCommands.releaseAllExcept(failure);
            }
            if (failure != null) {
                FailStops.rethrow(state == null ? failure : publishFatalFailure(failure));
            }
        }
    }

    static final class PendingLate {
        final PlayerState state;
        final ServerPlayer player;
        final ServerGamePacketListenerImpl listener;
        final IslandPlayerTurnSession.OwnerStamp owner;
        final IslandPlayerTurnSession.EarlyPermit<InboundPacket> permit;
        final long unitL;
        final long mainL;
        /** Under state: source execution selected, or a Main marker may reserve the slot. */
        boolean sourceListenerSelected;
        /** Under state: tracking snapshot released this turn's self tracker to a Main late transfer. */
        boolean trackingReleasedToMainLate;
        InboundPacket mainListenerMarker;
        ListenerTurnAdmission mainListenerAdmission;
        int mainListenerServerTick;

        PendingLate(PlayerState state, ServerPlayer player, ServerGamePacketListenerImpl listener,
                    IslandPlayerTurnSession.OwnerStamp owner,
                    IslandPlayerTurnSession.EarlyPermit<InboundPacket> permit) {
            this.state = state;
            this.player = player;
            this.listener = listener;
            this.owner = owner;
            this.permit = permit;
            this.unitL = ((EpochDomain) owner.domainIdentity()).unitGameTime;
            this.mainL = MainClock.tick();
        }

        /** Caller holds state. */
        boolean matchesSourceOwnerLocked(IslandRegistry.PIsland island) {
            return owner.playerIdentity() == player
                    && owner.listenerIdentity() == listener
                    && owner.islandIdentity() == island
                    && owner.islandId() == island.id
                    && owner.islandGeneration() == island.gen
                    && owner.domainIdentity() == island.domain
                    && owner.kind() == IslandPlayerTurnSession.PlayerKind.REAL
                    && permit.owner().matchesExactly(owner);
        }
    }

    /** Exact state identity prepared before any lifecycle depth is incremented. */
    static final class LifecycleBodyToken {
        final PlayerState state;
        boolean armed;
        MainHandoffContinuation completedHandoff;

        private LifecycleBodyToken(PlayerState state) {
            this.state = state;
        }
    }

    private static final class TurnContext {
        final PlayerState state;
        final ServerPlayer player;
        final IslandRegistry.PIsland island;
        final IslandPlayerTurnSession.OwnerStamp owner;
        final IslandPlayerTurnSession.EarlyPermit<InboundPacket> permit;
        final boolean late;
        /** Turn at the unit head: packets only, no entity body. */
        boolean packetsOnly;
        boolean serverPlayerTickEntered;
        boolean packetBodyEntered;

        TurnContext(PlayerState state, ServerPlayer player, IslandRegistry.PIsland island,
                    IslandPlayerTurnSession.OwnerStamp owner,
                    IslandPlayerTurnSession.EarlyPermit<InboundPacket> permit, boolean late) {
            this.state = state;
            this.player = player;
            this.island = island;
            this.owner = owner;
            this.permit = permit;
            this.late = late;
        }
    }

    private static void enterTurn(TurnContext context) {
        TURN.set(context);
        if (Thread.currentThread() instanceof RegionWorkerThread worker) worker.turnPlayer = context.player;
    }

    private static void leaveTurn() {
        if (Thread.currentThread() instanceof RegionWorkerThread worker) worker.turnPlayer = null;
        TURN.remove();
    }

    private record PredictedBlockChange(long position, IslandPlayerTurnSession.OwnerStamp owner) {}

    public static boolean enabledForAsync() {
        return RegionalPlayerEntityTicksV2.enabled() && RegionScheduler.anyAsyncActive();
    }

    static boolean enabledForAsync(RegionizedServer rs) {
        return rs != null && rs.asyncActive && RegionalPlayerEntityTicksV2.enabled();
    }

    /** Physical Main. True when Main owns {@code player} or its handoff to Main is in flight. */
    static boolean betweenIslandOwners(ServerPlayer player) {
        if (!(player instanceof AsyncIslandPlayerAccess)) return false;
        PlayerState state = state(player);
        if (state == null) return false;
        synchronized (state) {
            IslandPlayerTurnSession.Phase phase = state.session.view().phase();
            return phase != IslandPlayerTurnSession.Phase.DISCONNECTED && !state.mainDisconnectPending
                    && (isMainHandoffPhase(phase) || !isIslandListenerOwnedPhase(phase));
        }
    }

    static PlayerState state(ServerPlayer player) {
        // The listener binding, not a player replacement's fresh field, owns ingress.
        ServerGamePacketListenerImpl listener = player == null ? null : player.connection;
        if (listener instanceof AsyncIslandListenerAccess access) {
            PlayerState bound = access.fabrolia$asyncIslandPlayerState();
            if (bound != null) return bound;
        }
        return ((AsyncIslandPlayerAccess) player).fabrolia$asyncIslandPlayerState();
    }

    private static PlayerState bindListenerState(ServerGamePacketListenerImpl listener) {
        AsyncIslandListenerAccess listenerAccess = (AsyncIslandListenerAccess) listener;
        PlayerState bound = listenerAccess.fabrolia$asyncIslandPlayerState();
        if (bound != null) return bound;
        ServerPlayer player = listener.player;
        if (!(player instanceof AsyncIslandPlayerAccess)
                || classifyPlayer(player) == null || !enabledForAsync()) return null;
        return bindListenerIdentity(listener);
    }

    /** Listener-lifetime identity, independent of island eligibility. */
    private static PlayerState bindListenerIdentity(ServerGamePacketListenerImpl listener) {
        AsyncIslandListenerAccess listenerAccess = (AsyncIslandListenerAccess) listener;
        PlayerState bound = listenerAccess.fabrolia$asyncIslandPlayerState();
        if (bound != null) return bound;
        if (!(listener.player instanceof AsyncIslandPlayerAccess access)) return null;
        listenerAccess.fabrolia$bindAsyncIslandPlayerState(access.fabrolia$asyncIslandPlayerState());
        return listenerAccess.fabrolia$asyncIslandPlayerState();
    }

    static boolean hasAttachedOwner(ServerPlayer player) {
        IslandPlayerTurnSession.PlayerKind kind = classifyPlayer(player);
        if (!(player instanceof AsyncIslandPlayerAccess) || kind == null) return false;
        PlayerState state = state(player);
        synchronized (state) {
            var owner = state.session.ownerInPhase(phase -> phase != IslandPlayerTurnSession.Phase.MAIN
                    && phase != IslandPlayerTurnSession.Phase.DISCONNECTED);
            return owner != null
                    && owner.playerIdentity() == player
                    && owner.listenerIdentity() == player.connection
                    && owner.kind() == kind;
        }
    }

    /**
     * Runs Main's optional chunk-view reconciliation while holding both the island claim and a Main
     * execution lease. Claim is acquired first and released last so an island turn never observes a
     * lease and bounces to Main, and no other island can rebind an idle session mid-view.
     */
    public static boolean tryRunMainTrackingView(ServerPlayer player, Runnable body) {
        if (physicalMain(player) != MinecraftThreadCheck.YES) {
            throw new IllegalStateException("Main tracking view entered off physical Main");
        }
        PlayerState state = player instanceof AsyncIslandPlayerAccess ? state(player) : null;
        RegionizedServer runtime = RegionScheduler.forLevel(player.level());
        IslandRegistry.PIsland owner = state != null
                && state.session.ownerInPhase(IslandPlayerTurnSession.Phase.ISLAND_READY::equals)
                        instanceof IslandPlayerTurnSession.OwnerStamp stamp
                && stamp.islandIdentity() instanceof IslandRegistry.PIsland attached
                ? attached : islandHere(runtime, player);
        if (!viewIdleAt(state, player, runtime, owner)) return false;
        MainExecutionLease lease = null;
        boolean release = false;
        boolean ran = false;
        Throwable failure = null;
        try {
            if (owner == null
                    || (runtime != null && runtime.currentThreadHoldsAllClaims())
                    || IslandCommands.mainHolds(owner) || IslandCommands.mainFenceOwns(owner)
                    || (release = IslandCommands.tryMainClaim(owner, "tracking view"))) {
                if (state == null) {
                    lease = new MainExecutionLease(null, true);
                } else {
                    synchronized (state) {
                        if (viewIdleAt(state, player, runtime, owner)) {
                            if (state.mainExecutionLeases == Integer.MAX_VALUE) {
                                throw new IllegalStateException("A5 Main execution lease count exhausted");
                            }
                            lease = new MainExecutionLease(state, true);
                            state.mainExecutionLeases++;
                        }
                    }
                }
                if (lease != null) {
                    RegionScheduler.runSuccessBodyIfHealthy(body);
                    ran = true;
                }
            }
        } catch (Throwable thrown) {
            failure = publishFatalFailure(thrown);
        } finally {
            if (lease != null) {
                try {
                    failure = lease.finish(failure);
                } catch (Throwable cleanup) {
                    failure = publishFatalFailure(FailStops.mergeFailure(failure, cleanup));
                }
            }
            if (release) {
                try {
                    IslandCommands.mainRelease(owner);
                } catch (Throwable cleanup) {
                    failure = publishFatalFailure(FailStops.mergeFailure(failure, cleanup));
                }
            }
        }
        if (failure != null) FailStops.rethrow(publishFatalFailure(failure));
        RegionScheduler.commitSuccessIfHealthy(() -> {});
        return ran;
    }

    private static IslandRegistry.PIsland islandHere(RegionizedServer runtime, ServerPlayer player) {
        return runtime == null ? null : runtime.islandOwnerOfChunk(player.chunkPosition().pack());
    }

    /**
     * Reconciles tracking views of this island's ready players in vanilla's post-broadcast slot
     * so view-distance changes and same-level teleports do not wait for Main to win a claim race.
     */
    static void updateIslandChunkTracking(RegionizedServer rs, IslandRegistry.PIsland island) {
        if (island.playerStates.isEmpty() || !enabledForAsync(rs)) return;
        var source = rs.level.getChunkSource();
        if (source == null || !(source.chunkMap instanceof RegionTickingAccess chunkMap)) return;
        for (PlayerState state : island.playerStates) {
            RegionScheduler.throwWorkerFailureIfAny();
            ServerPlayer player;
            synchronized (state) {
                if (state.mainExecutionLeases != 0 || hasOwnerAdmissionCutLocked(state)) continue;
                var view = state.session.view();
                if (view.phase() != IslandPlayerTurnSession.Phase.ISLAND_READY) continue;
                var owner = view.owner();
                if (owner == null || owner.islandIdentity() != island
                        || owner.domainIdentity() != island.domain
                        || !(owner.playerIdentity() instanceof ServerPlayer sp)
                        || owner.listenerIdentity() != sp.connection
                        || sp.level() != rs.level || sp.isRemoved()
                        // After a split or a teleport another island may already run this player's turn.
                        || rs.islandOwnerOfChunk(sp.chunkPosition().pack()) != island) {
                    continue;
                }
                player = sp;
            }
            chunkMap.fabrolia$updateIslandChunkTracking(player);
        }
    }

    /** True when no turn is running/pending and only {@code owner} (if any) can start one. */
    private static boolean viewIdleAt(PlayerState state, ServerPlayer player, RegionizedServer runtime,
                                      IslandRegistry.PIsland owner) {
        if (state == null) return true;
        synchronized (state) {
            if (state.netherReservation != null || state.mainDisconnectPending) return false;
            var view = state.session.view();
            IslandRegistry.PIsland here = islandHere(runtime, player);
            if (view.phase() == IslandPlayerTurnSession.Phase.MAIN) return here == owner;
            var stamp = view.owner();
            return view.phase() == IslandPlayerTurnSession.Phase.ISLAND_READY
                    && stamp != null && stamp.playerIdentity() == player
                    && stamp.listenerIdentity() == player.connection
                    && owner != null && stamp.islandIdentity() == owner
                    && stamp.islandId() == owner.id && stamp.islandGeneration() == owner.gen
                    && stamp.domainIdentity() == owner.domain && !owner.retired
                    && (here == null || here == owner);
        }
    }

    /**
     * Transfers a detached self-tracker through a quiescent A5 close. Caller holds all island claims and {@code
     * tracker}.
     */
    static boolean handoffTrackingTopologyGapLocked(ServerPlayer player, IslandTrackedEntityAccess tracker) {
        return handoffTrackingTopologyGapLocked(player, tracker, player == null ? null : classifyPlayer(player));
    }

    /** {@code kind} is {@link #classifyPlayer}'s answer (tests may pass their own). */
    static boolean handoffTrackingTopologyGapLocked(ServerPlayer player, IslandTrackedEntityAccess tracker,
                                                    IslandPlayerTurnSession.PlayerKind kind) {
        if (player == null || tracker == null || !Thread.holdsLock(tracker)) {
            throw new IllegalStateException("A5 topology-gap tracker handoff without tracker lock");
        }
        if (!(player instanceof AsyncIslandPlayerAccess) || kind == null) return false;
        if (!IslandEntityTracking.currentLivePlayerTrackerLocked(tracker, player)
                || tracker.fabrolia$islandTrackingOwner() != null) {
            throw new IllegalStateException("A5 topology-gap handoff lost its detached live self-tracker");
        }
        if (!(player.level() instanceof ServerLevel level)) {
            throw new IllegalStateException("A5 topology-gap handoff lost its level");
        }
        RegionizedServer runtime = RegionScheduler.forLevel(level);
        if (runtime == null || runtime.level != level
                || physicalMain(player) != MinecraftThreadCheck.YES
                || !runtime.currentThreadHoldsAllClaims()
                || runtime.islandOwnerOfChunk(player.chunkPosition().pack()) != null) {
            throw new IllegalStateException("A5 topology-gap handoff lacks its physical-Main all-claims gap");
        }

        PlayerState state = state(player);
        synchronized (state) {
            IslandPlayerTurnSession.View view = state.session.view();
            IslandPlayerTurnSession.OwnerStamp owner = view.owner();
            IslandPlayerTurnSession.Phase phase = view.phase();
            ServerGamePacketListenerImpl listener = player.connection;
            if (owner == null) return false;
            requireTopologyGapBindingLocked(state, player, listener, owner, kind, tracker, phase);
            if (phase != IslandPlayerTurnSession.Phase.ISLAND_READY
                    && phase != IslandPlayerTurnSession.Phase.MAIN_HANDOFF) {
                throw new IllegalStateException("A5 topology-gap handoff observed non-quiescent phase " + phase);
            }
            TrackingTopologyGap existing = state.trackingTopologyGap;
            if (existing != null) {
                if (existing.state != state || existing.player != player
                        || existing.listener != listener || existing.tracker != tracker
                        || existing.sessionEpoch != owner.sessionEpoch()) {
                    throw new IllegalStateException("A5 topology-gap handoff crossed an existing tracker receipt");
                }
                if (tracker.fabrolia$hasPendingIslandPairings()
                        && existing.publicationDisposition != TrackingPublicationDisposition.SUPPRESSED) {
                    existing.publicationDisposition = TrackingPublicationDisposition.OWED;
                }
                return true;
            }
            TrackingTopologyGap receipt = new TrackingTopologyGap(
                    state, player, listener, tracker, owner.sessionEpoch(), TrackingPublicationDisposition.OWED);
            state.trackingTopologyGap = receipt;
            state.eligible = false;
            state.lifecycleInvalidated = true;
            if (phase == IslandPlayerTurnSession.Phase.ISLAND_READY) {
                MainFallbackStats.HANDOFFS.increment("topology gap");
            }
            if (phase == IslandPlayerTurnSession.Phase.ISLAND_READY
                    && !scheduleMainHandoffLocked(state, player, false)) {
                state.trackingTopologyGap = null;
                throw new IllegalStateException("A5 topology-gap tracker could not enter its exact Main handoff");
            }
            return true;
        }
    }

    /** Caller holds {@code state}. Fail-stops unless the exact binding holds. */
    private static void requireTopologyGapBindingLocked(
            PlayerState state, ServerPlayer player, ServerGamePacketListenerImpl listener,
            IslandPlayerTurnSession.OwnerStamp owner, IslandPlayerTurnSession.PlayerKind kind,
            IslandTrackedEntityAccess tracker, IslandPlayerTurnSession.Phase phase) {
        String broken = topologyGapBindingFailuresLocked(state, player, listener, owner, kind, tracker, phase);
        if (broken != null) {
            throw new IllegalStateException(
                    "A5 topology-gap handoff lost its exact player/session binding: "
                            + broken + " (player=" + player.getScoreboardName()
                            + " phase=" + phase + " sessionEpoch=" + owner.sessionEpoch() + ")");
        }
    }

    /** Caller holds {@code state}. Returns null when binding holds, else space-separated broken legs. */
    private static String topologyGapBindingFailuresLocked(
            PlayerState state, ServerPlayer player, ServerGamePacketListenerImpl listener,
            IslandPlayerTurnSession.OwnerStamp owner, IslandPlayerTurnSession.PlayerKind kind,
            IslandTrackedEntityAccess tracker, IslandPlayerTurnSession.Phase phase) {
        StringBuilder broken = new StringBuilder();
        if (listener == null) broken.append(" listener=null");
        else if (listener.player != player) broken.append(" listener.player");
        if (owner.playerIdentity() != player) broken.append(" owner.player");
        if (owner.listenerIdentity() != listener) broken.append(" owner.listener");
        if (owner.kind() != kind) broken.append(" owner.kind");
        if (state.listenerGate != listener) broken.append(" listenerGate");
        if (!state.trackingPublication.matches(tracker, owner)) {
            broken.append(state.trackingPublication.retiredGeneration(owner)
                    ? " trackingPublication(retired)" : " trackingPublication(mismatch)");
        }
        if (state.mainDisconnectPending) broken.append(" mainDisconnectPending");
        if (state.lifecycleMutationBodyDepth != 0) {
            broken.append(" lifecycleMutationBodyDepth=").append(state.lifecycleMutationBodyDepth);
        }
        if (state.pendingLifecycleHandoff != null) broken.append(" pendingLifecycleHandoff");
        // A soft audited mutation whose handoff is already in flight shares that handoff if a rebuild leaves the player
        // ownerless.
        if (state.auditedLifecycleMutationPending && phase != IslandPlayerTurnSession.Phase.MAIN_HANDOFF) {
            broken.append(" auditedLifecycleMutationPending");
        }
        if (state.hardLifecycleExitPending) broken.append(" hardLifecycleExitPending");
        if (state.lifecycleInvalidated && phase != IslandPlayerTurnSession.Phase.MAIN_HANDOFF) {
            broken.append(" lifecycleInvalidated");
        }
        return broken.isEmpty() ? null : broken.substring(1);
    }

    /** Installs the route shield before detaching a post-physics source tracker. Caller holds tracker -> state. */
    static void handoffPostPhysicsTrackingGapLocked(PendingLate pending, IslandTrackedEntityAccess tracker,
                                                    boolean suppressPublication) {
        if (pending == null || tracker == null || !Thread.holdsLock(tracker) || !Thread.holdsLock(pending.state)) {
            throw new IllegalStateException("A5 post-physics tracker handoff without tracker -> state lock");
        }
        PlayerState state = pending.state;
        IslandPlayerTurnSession.View view = state.session.view();
        IslandPlayerTurnSession.OwnerStamp owner = view.owner();
        if (!(pending.owner.islandIdentity() instanceof IslandRegistry.PIsland source)
                || view.phase() != IslandPlayerTurnSession.Phase.LATE_RUNNING
                || owner == null || !owner.matchesExactly(pending.owner)
                || owner.kind() != IslandPlayerTurnSession.PlayerKind.REAL
                || state.listenerGate != pending.listener
                || !state.session.isRunningRealLate(pending.permit)
                || !IslandEntityTracking.currentLivePlayerTrackerLocked(tracker, pending.player)
                || !state.trackingPublication.matches(tracker, pending.owner)
                || tracker.fabrolia$islandTrackingOwner() != source
                || !source.pendingEntityUpdates.contains(tracker)) {
            throw new IllegalStateException("A5 post-physics tracker handoff lost its exact source binding");
        }
        if (!suppressPublication
                && (pending.player.connection != pending.listener
                || state.mainDisconnectPending
                || state.hardLifecycleExitPending
                || classifyPlayer(pending.player) != owner.kind())) {
            throw new IllegalStateException("A5 publishable post-physics tracker handoff lost live authority");
        }
        if (state.trackingTopologyGap != null) {
            throw new IllegalStateException("A5 post-physics tracker handoff crossed an existing receipt");
        }
        TrackingPublicationDisposition disposition = suppressPublication
                ? TrackingPublicationDisposition.SUPPRESSED
                : tracker.fabrolia$hasPendingIslandPairings()
                ? TrackingPublicationDisposition.OWED
                : TrackingPublicationDisposition.NONE;
        state.trackingTopologyGap = new TrackingTopologyGap(
                state, pending.player, pending.listener, tracker, pending.owner.sessionEpoch(), disposition);
        state.eligible = false;
        state.lifecycleInvalidated = true;
    }

    /** Exact receipt shield while its accepted Main closer owns publication. */
    static boolean ownsTrackingTopologyGap(ServerPlayer player, IslandTrackedEntityAccess tracker) {
        if (player == null || tracker == null || !Thread.holdsLock(tracker)
                || !(player instanceof AsyncIslandPlayerAccess)) return false;
        PlayerState state = state(player);
        synchronized (state) {
            TrackingTopologyGap receipt = state.trackingTopologyGap;
            if (receipt == null) return false;
            if (receipt.state != state || receipt.player != player
                    || receipt.tracker != tracker
                    || !state.mainDisconnectPending
                    && receipt.publicationDisposition != TrackingPublicationDisposition.SUPPRESSED
                    && receipt.listener != player.connection) {
                throw new IllegalStateException("A5 topology-gap publication crossed its exact receipt");
            }
            IslandPlayerTurnSession.View view = state.session.view();
            IslandPlayerTurnSession.Phase phase = view.phase();
            IslandPlayerTurnSession.OwnerStamp owner = view.owner();
            boolean sourcePhase = phase == IslandPlayerTurnSession.Phase.LATE_RUNNING
                    || phase == IslandPlayerTurnSession.Phase.ISLAND_READY;
            boolean handoffPhase = phase == IslandPlayerTurnSession.Phase.MAIN_HANDOFF
                    || phase == IslandPlayerTurnSession.Phase.MAIN_DRAINING;
            boolean ownerPhase = sourcePhase || handoffPhase;
            boolean mainPhase = phase == IslandPlayerTurnSession.Phase.MAIN;
            if (!ownerPhase && !mainPhase
                    || ownerPhase && (owner == null
                    || owner.playerIdentity() != player
                    || owner.listenerIdentity() != receipt.listener
                    || owner.sessionEpoch() != receipt.sessionEpoch
                    || !state.trackingPublication.matches(tracker, owner)
                    || state.eligible || !state.lifecycleInvalidated)
                    || mainPhase && (owner != null
                    || state.trackingPublication.tracker() != null
                    || state.trackingPublication.sessionEpoch() != -1L)) {
                throw new IllegalStateException("A5 topology-gap receipt lost its Main-close authority");
            }
            // Suppress stale publication until terminal disconnect cleanup retires the tracker.
            if (state.mainDisconnectPending) {
                receipt.publicationDisposition = TrackingPublicationDisposition.SUPPRESSED;
            } else if (receipt.publicationDisposition != TrackingPublicationDisposition.SUPPRESSED) {
                receipt.publicationDisposition = TrackingPublicationDisposition.OWED;
            }
            return true;
        }
    }

    /** Tracker-side terminal barrier for a hard lifecycle close; clears receipt once SUPPRESSED. */
    static boolean suppressTrackingTopologyGapIfRequired(TrackingTopologyGap receipt) {
        if (receipt == null || !Thread.holdsLock(receipt.tracker)) {
            throw new IllegalStateException("A5 topology-gap suppression without tracker lock");
        }
        synchronized (receipt.state) {
            IslandPlayerTurnSession.Phase phase = receipt.state.session.view().phase();
            if (receipt.state.trackingTopologyGap != receipt) {
                if (receipt.state.trackingTopologyGap == null
                        && (phase == IslandPlayerTurnSession.Phase.DISCONNECTED
                        || receipt.tracker.fabrolia$islandTrackingState()
                        == IslandTrackedEntityAccess.TRACKING_RETIRED)) {
                    return true;
                }
                throw new IllegalStateException("A5 terminal topology-gap lost its exact receipt");
            }
            if (receipt.publicationDisposition != TrackingPublicationDisposition.SUPPRESSED) return false;
            if (phase != IslandPlayerTurnSession.Phase.MAIN
                    || receipt.state.trackingPublication.tracker() != null
                    || receipt.state.trackingPublication.sessionEpoch() != -1L) {
                throw new IllegalStateException("A5 suppressed topology-gap lost its terminal Main binding");
            }
            receipt.state.trackingTopologyGap = null;
            return true;
        }
    }

    /** Caller holds {@code receipt.tracker}. Pure read: true when cleared and disconnected or tracker retired. */
    static boolean trackingTopologyGapRetiredLocked(TrackingTopologyGap receipt) {
        if (receipt == null || !Thread.holdsLock(receipt.tracker)) {
            throw new IllegalStateException("A5 topology-gap retirement read without tracker lock");
        }
        synchronized (receipt.state) {
            return receipt.state.trackingTopologyGap == null
                    && (receipt.state.session.view().phase() == IslandPlayerTurnSession.Phase.DISCONNECTED
                    || receipt.tracker.fabrolia$islandTrackingState() == IslandTrackedEntityAccess.TRACKING_RETIRED);
        }
    }

    /** Returns whether publication is owed once the ordered Main prefix completes, or null if still pending. */
    static Boolean trackingTopologyGapPublicationIfReady(TrackingTopologyGap receipt) {
        if (receipt == null || !Thread.holdsLock(receipt.tracker)) {
            throw new IllegalStateException("A5 topology-gap obligation read without tracker lock");
        }
        synchronized (receipt.state) {
            if (receipt.state.trackingTopologyGap != receipt
                    || receipt.publicationDisposition == TrackingPublicationDisposition.SUPPRESSED
                    || receipt.state.session.view().phase() != IslandPlayerTurnSession.Phase.MAIN
                    || receipt.player.connection != receipt.listener
                    || receipt.listener.player != receipt.player
                    || receipt.state.trackingPublication.tracker() != null
                    || receipt.state.trackingPublication.sessionEpoch() != -1L) {
                throw new IllegalStateException("A5 topology-gap obligation lost its exact Main receipt");
            }
            boolean netherPrefixComplete = receipt.state.netherReservation != null
                    && receipt.state.netherReservation.player == receipt.player
                    && receipt.state.netherReservation.listener == receipt.listener
                    && receipt.state.mainIngress.peekFirst() == receipt.state.netherReservation.marker;
            if (receipt.state.mainIngressScheduled
                    || receipt.state.mainIngressHandlerActive
                    || receipt.state.mainEntityFallbackPending
                    || receipt.state.mainEntityFallbackAdmitted
                    || receipt.state.activeMainEntityFallback != null
                    || receipt.state.mainDisconnectPending
                    || !receipt.state.mainIngress.isEmpty() && !netherPrefixComplete) {
                return null;
            }
            if (receipt.state.owedMainEntityOrdinals != 0 && !netherPrefixComplete) {
                throw new IllegalStateException("A5 topology-gap receipt found an unarmed Main entity ordinal");
            }
            return receipt.publicationDisposition == TrackingPublicationDisposition.OWED;
        }
    }

    /** Consumes the exact gap receipt after its optional publication attempt. */
    static void completeTrackingTopologyGap(TrackingTopologyGap receipt, boolean publicationAttempted) {
        if (receipt == null || !Thread.holdsLock(receipt.tracker)) {
            throw new IllegalStateException("A5 topology-gap completion without tracker lock");
        }
        synchronized (receipt.state) {
            TrackingPublicationDisposition expected = publicationAttempted
                    ? TrackingPublicationDisposition.OWED : TrackingPublicationDisposition.NONE;
            if (receipt.state.trackingTopologyGap != receipt
                    || receipt.publicationDisposition != expected
                    || receipt.state.session.view().phase() != IslandPlayerTurnSession.Phase.MAIN
                    || receipt.player.connection != receipt.listener
                    || receipt.listener.player != receipt.player
                    || receipt.state.trackingPublication.tracker() != null
                    || receipt.state.trackingPublication.sessionEpoch() != -1L) {
                throw new IllegalStateException("A5 topology-gap completion lost its exact Main receipt");
            }
            receipt.state.trackingTopologyGap = null;
        }
    }

    /** Compare-clear performed while the retiring tracker monitor is held. */
    static void clearTrackingPublicationTracker(ServerPlayer player, IslandTrackedEntityAccess tracker) {
        if (!(player instanceof AsyncIslandPlayerAccess) || tracker == null) return;
        PlayerState state = state(player);
        synchronized (state) {
            state.trackingPublication.retire(tracker);
            if (state.trackingTopologyGap != null && state.trackingTopologyGap.tracker == tracker) {
                state.trackingTopologyGap = null;
            }
        }
    }

    /** Exact player ownership predicate used by island entity publication. */
    static boolean ownsTrackingPublication(ServerPlayer player, IslandRegistry.PIsland island) {
        if (!(player instanceof AsyncIslandPlayerAccess) || island == null) return false;
        PlayerState state = state(player);
        synchronized (state) {
            return ownsTrackingPublicationLocked(state, player, island);
        }
    }

    /** Holds the exact PlayerState edge across the ServerEntity state machine. */
    static boolean runTrackingPublicationIfOwned(ServerPlayer player, IslandRegistry.PIsland island,
                                                 Runnable publication) {
        if (!(player instanceof AsyncIslandPlayerAccess) || island == null) return false;
        PlayerState state = state(player);
        synchronized (state) {
            if (!ownsTrackingPublicationLocked(state, player, island)) return false;
            try {
                publication.run();
            } catch (Throwable failure) {
                // Select W before releasing the state lock so later publication cannot observe partial state.
                FailStops.rethrow(publishFatalFailure(failure));
            }
            return true;
        }
    }

    private static boolean ownsTrackingPublicationLocked(PlayerState state, ServerPlayer player,
                                                         IslandRegistry.PIsland island) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException("A5 tracking ownership read without state lock");
        }
        IslandPlayerTurnSession.View view = state.session.view();
        IslandPlayerTurnSession.OwnerStamp owner = view.owner();
        return owner != null
                && owner.playerIdentity() == player
                && owner.listenerIdentity() == player.connection
                && owner.islandIdentity() == island
                && view.phase() == IslandPlayerTurnSession.Phase.ISLAND_READY
                && state.eligible
                && !state.lifecycleInvalidated
                && !state.mainDisconnectPending;
    }

    /**
     * Caller holds state. True while a physical disconnect is retained behind an island-held late
     * slot (EARLY_DONE or LATE_RUNNING); until the session leaves those phases, the island keeps
     * the self tracker's cadence regardless of any queued Main marker.
     */
    static boolean disconnectRetainedBehindIslandLateLocked(PlayerState state) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException("A5 retained-disconnect proof without state lock");
        }
        PendingLate pending = state.pendingRealLate;
        return physicalDisconnectRetainedLocked(state)
                && pending != null
                && (state.session.isAwaitingRealLate(pending.permit)
                || state.session.isRunningRealLate(pending.permit));
    }

    /**
     * Caller holds tracker -> state. Shields any self tracker of a disconnecting player from
     * publication/pairing/handoff until {@link DeferredPhysicalDisconnect} retires it, except the
     * bound tracker of a late slot the island still holds.
     */
    static boolean retainedDisconnectShieldsLocked(PlayerState state, IslandTrackedEntityAccess tracker) {
        if (tracker == null || !Thread.holdsLock(tracker) || !Thread.holdsLock(state)) {
            throw new IllegalStateException("A5 retained-disconnect shield without tracker -> state lock");
        }
        if (!physicalDisconnectRetainedLocked(state)) return false;
        PendingLate pending = state.pendingRealLate;
        return !(disconnectRetainedBehindIslandLateLocked(state)
                && state.trackingPublication.matches(tracker, pending.owner));
    }

    /** Caller holds state. True while a physical disconnect is retained and its body has not run. */
    static boolean physicalDisconnectRetainedLocked(PlayerState state) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException("A5 retained-disconnect read without state lock");
        }
        return state.mainDisconnectPending && state.deferredPhysicalDisconnect != null;
    }

    /** ReconfigurationDeparture: true between early and late halves of an island turn (including Main replay). */
    static boolean lateHalfPending(ServerGamePacketListenerImpl listener) {
        if (!(listener instanceof AsyncIslandListenerAccess access)) return false;
        PlayerState state = access.fabrolia$asyncIslandPlayerState();
        if (state == null) return false;
        synchronized (state) {
            return state.pendingRealLate != null;
        }
    }

    /** ReconfigurationDeparture (server stop): true while a physical disconnect is retained. */
    static boolean disconnectRetained(ServerGamePacketListenerImpl listener) {
        if (!(listener instanceof AsyncIslandListenerAccess access)) return false;
        PlayerState state = access.fabrolia$asyncIslandPlayerState();
        if (state == null) return false;
        synchronized (state) {
            return physicalDisconnectRetainedLocked(state);
        }
    }

    /**
     * Server stop (physical Main, runtime stopped, ingress closed). Finishes {@code listener}'s
     * queued A5 work without pumping the server queue: lands any in-flight handoff closer, moves
     * unentered command markers behind the late-half marker, drains Main ingress to replay the
     * owed late half, and runs any retained physical disconnect.
     */
    static void settleOwnWorkAtStop(ServerGamePacketListenerImpl listener) {
        if (!(listener instanceof AsyncIslandListenerAccess access)) return;
        PlayerState state = access.fabrolia$asyncIslandPlayerState();
        if (state == null) return;
        MainHandoffContinuation closer;
        synchronized (state) {
            closer = state.pendingRealLate != null && isMainHandoffPhase(state.session.view().phase())
                    ? state.publishedCloser : null;
        }
        if (closer != null && !closer.landEarly(PlayerTickOrder.WAIT_NANOS)) {
            LOGGER.warn("Main handoff of {} did not land at server stop", listener.player == null
                    ? listener : listener.player.getScoreboardName());
        }
        MainIngressTask ingress;
        boolean drainLeftForCommand;
        synchronized (state) {
            boolean moved = state.pendingRealLate != null
                    && moveCommandsBehindLateHalfAtStopLocked(state, listener, state.pendingRealLate);
            ingress = state.pendingRealLate != null ? state.queuedIngressTask : null;
            // Ingress already ran and paused at a moved command: drain stays closed for that command's task.
            drainLeftForCommand = moved && ingress == null && state.mainIngressScheduled
                    && state.mainExecutionLeases == 0;
        }
        if (ingress != null) ingress.run();
        else if (drainLeftForCommand) runFailStopMainTask(() -> drainMainIngress(state, listener));
        DeferredPhysicalDisconnect retained;
        synchronized (state) {
            retained = state.pendingRealLate == null && physicalDisconnectRetainedLocked(state)
                    ? state.deferredPhysicalDisconnect : null;
        }
        if (retained != null) retained.runOnce();
    }

    /** Physical Main, post-failure with no workers left. Runs any retained disconnect waiting on the turn. */
    static void forgetOpenTurn(ServerGamePacketListenerImpl listener) {
        OWED_BATCHES.clear();
        if (!(listener instanceof AsyncIslandListenerAccess access)) return;
        PlayerState left = access.fabrolia$asyncIslandPlayerState();
        if (left == null) return;
        DeferredPhysicalDisconnect waiting;
        synchronized (left) {
            if (left.session.phase() == IslandPlayerTurnSession.Phase.DISCONNECTED) return;
            waiting = left.deferredPhysicalDisconnect;
        }
        access.fabrolia$unbindAsyncIslandPlayerState(left);
        access.fabrolia$bindAsyncIslandPlayerState(new PlayerState());
        if (waiting != null && waiting.claimed.compareAndSet(false, true)) {
            runPhysicalMainDisconnect(listener, waiting.server, waiting.body);
        }
    }

    /**
     * State lock: moves command markers ahead of {@code pending}'s marker to just behind it, preserving order.
     * Needed because only a command's task in the unpumped server queue may consume its marker, and matches
     * vanilla (a tick runs before a command sent during it; commands still queued at stop run after removal or never).
     */
    private static boolean moveCommandsBehindLateHalfAtStopLocked(
            PlayerState state, ServerGamePacketListenerImpl listener, PendingLate pending) {
        InboundPacket marker = pending.mainListenerMarker;
        if (marker == null || state.listenerGate != listener || state.mainIngressHandlerActive
                || state.session.view().phase() != IslandPlayerTurnSession.Phase.MAIN
                || state.activeMainEntityFallback != null || state.mainEntityFallbackPending
                || state.netherReservation != null) {
            return false;
        }
        ArrayList<InboundPacket> commands = new ArrayList<>();
        ArrayList<InboundPacket> reordered = new ArrayList<>(state.mainIngress.size());
        boolean reached = false;
        for (InboundPacket inbound : state.mainIngress) {
            if (inbound == marker) {
                reached = true;
                reordered.add(inbound);
                reordered.addAll(commands);
            } else if (!reached && AsyncIslandPacketContinuations.isMainCommandPacket(inbound.packet())) {
                if (inbound.entityOrdinal() || inbound.isRoutedMutation() || inbound.listener() != listener) {
                    throw new IllegalStateException("A5 stop settling found a corrupt Main command marker");
                }
                commands.add(inbound);
            } else {
                reordered.add(inbound);
            }
        }
        if (!reached || commands.isEmpty()) return false;
        state.mainIngress.clear();
        state.mainIngress.addAll(reordered);
        return true;
    }

    /** ReconfigurationDeparture: true once a Main disconnect of {@code listener} was accepted. */
    static boolean disconnectPending(ServerGamePacketListenerImpl listener) {
        if (!(listener instanceof AsyncIslandListenerAccess access)) return false;
        PlayerState state = access.fabrolia$asyncIslandPlayerState();
        return state != null && state.mainDisconnectPending;
    }

    /** Main must not enter the same tracker while an island/handoff owns it. */
    static boolean shouldDeferTrackingPublication(ServerPlayer player, IslandRegistry.PIsland island) {
        if (!(player instanceof AsyncIslandPlayerAccess) || island == null) return false;
        PlayerState state = state(player);
        synchronized (state) {
            IslandPlayerTurnSession.View view = state.session.view();
            IslandPlayerTurnSession.OwnerStamp owner = view.owner();
            return owner != null
                    && owner.playerIdentity() == player
                    && owner.listenerIdentity() == player.connection
                    && owner.islandIdentity() == island
                    && isIslandListenerOwnedPhase(view.phase())
                    && !state.mainDisconnectPending;
        }
    }

    /** Exact supported subclass classification; unknown subclasses remain Main-owned. */
    static IslandPlayerTurnSession.PlayerKind classifyPlayer(ServerPlayer player) {
        Class<?> type = player.getClass();
        if (type == ServerPlayer.class) return IslandPlayerTurnSession.PlayerKind.REAL;
        if (CARPET_FAKE.equals(type.getName())) return IslandPlayerTurnSession.PlayerKind.CARPET;
        if (type == realPlayerTypeForTest) return IslandPlayerTurnSession.PlayerKind.REAL;
        return null;
    }

    /** Unit fixtures only: lets a ServerPlayer test subclass exercise real-player paths; always null in a server. */
    private static volatile Class<?> realPlayerTypeForTest;

    static void classifyAsRealPlayerForTest(Class<? extends ServerPlayer> type) {
        realPlayerTypeForTest = type;
    }


    public static boolean isCarpetFake(ServerPlayer player) {
        return player != null && CARPET_FAKE.equals(player.getClass().getName());
    }

    /** Region entity-ordinal admission. Returns false only when MAIN_SYNC may execute this turn. */
    public static boolean tryRunEarly(Region region, ServerPlayer player) {
        if (region == null || player == null || !(player.level() instanceof ServerLevel level)) {
            return false;
        }
        RegionizedServer rs = RegionScheduler.forLevel(level);
        IslandRegistry.PIsland island = region.domain == null ? null : region.domain.owner;
        IslandPlayerTurnSession.PlayerKind kind = classifyPlayer(player);
        if (kind != null && region.domain != null) {
            PlayerState state = state(player);
            // A head packet may already have handed this tick's body to Main (e.g. death, mount).
            if (state.session.accountsFor(region.domain.tickToken())) return true;
            synchronized (state) {
                if (hasHadTheUnitsTickLocked(state)) return true;
            }
        }
        long currentChunk = player.chunkPosition().pack();
        if (!enabledForAsync(rs) || island == null || island.retired
                || region.domain != island.domain || kind == null
                || region.state() != RegionState.ACTIVE
                || !rs.regionMatches(region, player.chunkPosition())
                || rs.islandOwnerOfChunk(currentChunk) != island
                || !eligible(player, level, kind)) {
            return markMainFallback(player, true, earlyAdmissionFallbackCause(
                    rs, region, island, kind, player, level, currentChunk));
        }

        PlayerState state = state(player);
        long token = region.domain.tickToken();
        IslandPlayerTurnSession.OwnerStamp owner = null;
        Optional<IslandPlayerTurnSession.EarlyPermit<InboundPacket>> reserved = Optional.empty();
        IslandTrackedEntityAccess playerTracker = IslandEntityTracking.currentPlayerTracker(player);
        if (playerTracker == null) {
            return markMainFallback(player, true, "no player tracker");
        }
        // Lock order: tracker -> state. Hold self tracker across owner installation so sendChanges
        // never observes a live A5 owner before the tracker enters island-tail cadence.
        synchronized (playerTracker) {
            if (IslandEntityTracking.currentLivePlayerTrackerLocked(playerTracker, player)) {
                synchronized (state) {
                    if (sourceServedCurrentOrdinalLocked(state)) return true;
                    // Recheck inside both locks; a retired/replaced tracker declines before owner CAS.
                    if (IslandEntityTracking.currentLivePlayerTrackerLocked(playerTracker, player)) {
                        // Attach and the turn cutoff are one edge: this turn sees all that was published before.
                        IslandPlayerTurnSession.OwnerStamp priorOwner = state.session.view().owner();
                        owner = ensureOwner(state, player, player.connection, rs, island, region.domain, kind);
                        if (owner != null) {
                            IslandEntityTracking.attachPlayerTrackerAtAdmissionLocked(
                                    playerTracker, player, state, rs, island, owner, priorOwner);
                            boolean cutAtHead = headCutLocked(state, owner, token);
                            reserved = state.session.tryReserveEarly(owner, token,
                                    cutAtHead ? state.headCutoff : IslandPlayerTurnSession.ALL_PACKETS);
                            if (cutAtHead && state.headOpenedAtMainLoop && reserved.isPresent()) {
                                reserved.get().openedAtMainLoop = true;
                            }
                        }
                    }
                }
            }
        }
        if (owner == null) {
            return markMainFallback(player, true, "owner refused");
        }

        if (reserved.isEmpty()) {
            IslandPlayerTurnSession.View observed = state.session.view();
            if (observed.activeTurnToken() == token
                    || (observed.ledger().hasTerminal() && observed.ledger().lastTerminalToken() == token)) {
                return true;
            }
            return markMainFallback(player, true, "reservation refused");
        }
        IslandPlayerTurnSession.EarlyPermit<InboundPacket> permit = reserved.get();
        if (!stillCurrent(owner, player, rs, island, region.domain)) {
            Optional<IslandPlayerTurnSession.MainFallback<InboundPacket>> rollback =
                    state.session.tryMoveToMainFallback(permit);
            if (rollback.isEmpty() || !state.session.cancelMainFallbackBeforeBody(rollback.get())) {
                ServerGamePacketListenerImpl sessionListener =
                        owner.listenerIdentity() instanceof ServerGamePacketListenerImpl game ? game : null;
                synchronized (state) {
                    if (consumeExactTerminalPreBodyOrdinalLocked(state, player, sessionListener)) {
                        return true;
                    }
                }
                throw new IllegalStateException("A5 stale early reservation could not restore its exact token");
            }
            return markMainFallback(player, true, "stale reservation");
        }

        runReservedTurn(new TurnContext(state, player, island, owner, permit, false), rs);
        return true;
    }

    /** Runs one reserved turn: its packets, then the entity body unless {@code packetsOnly}. */
    private static void runReservedTurn(TurnContext context, RegionizedServer rs) {
        PlayerState state = context.state;
        ServerPlayer player = context.player;
        IslandPlayerTurnSession.OwnerStamp owner = context.owner;
        IslandPlayerTurnSession.EarlyPermit<InboundPacket> permit = context.permit;
        EpochDomain domain = (EpochDomain) owner.domainIdentity();
        Throwable failure = null;
        boolean complete = false;
        boolean bodyEntered = false;
        boolean turnInstalled = false;
        ReplayDisposition replayDisposition = ReplayDisposition.CONTINUE_ENTITY;
        try {
            if (TURN.get() != null) {
                throw new IllegalStateException("nested A5 player turn");
            }
            // Replay reserved FIFO before the irreversible entity-body edge; entered packet bodies are never retried.
            enterTurn(context);
            turnInstalled = true;
            replayDisposition = replayReservedPackets(context);
            boolean terminalPreBodyCancellation = false;
            if (replayDisposition == ReplayDisposition.CONTINUE_ENTITY && packetSessionChanged(context)) {
                throw new IllegalStateException("A5 player session changed before early body");
            }
            if (replayDisposition != ReplayDisposition.DISCONNECT) {
                // Send changed blocks and block entities before leaving the turn so a later handoff,
                // HOLD, or listener tick cannot send the prediction ACK first.
                sendPredictedBlockCorrections(state, player, player.connection, owner);
            }
            if (replayDisposition == ReplayDisposition.CONTINUE_ENTITY) {
                synchronized (state) {
                    if (state.mainDisconnectPending) {
                        replayDisposition = ReplayDisposition.DISCONNECT;
                    } else if (explicitLifecycleMutationPending(state)) {
                        replayDisposition = ReplayDisposition.LIFECYCLE_HANDOFF;
                    } else if (!(context.packetsOnly ? state.session.completePacketTurn(permit)
                            : state.session.enterIslandBody(permit))) {
                        ServerGamePacketListenerImpl sessionListener =
                                owner.listenerIdentity() instanceof ServerGamePacketListenerImpl game ? game : null;
                        if (consumeExactTerminalPreBodyOrdinalLocked(state, player, sessionListener)) {
                            terminalPreBodyCancellation = true;
                        } else {
                            throw new IllegalStateException("A5 early body lost its exact reserved claim");
                        }
                    } else if (context.packetsOnly) {
                        state.headOpenedAtMainLoop |= permit.openedAtMainLoop;
                    } else {
                        bodyEntered = true;
                    }
                }
            }
            if (terminalPreBodyCancellation) {
                if (TURN.get() != context) {
                    throw new IllegalStateException("A5 terminal pre-body cancellation lost its turn context");
                }
                leaveTurn();
                return;
            }
            if (bodyEntered) {
                if (!stillCurrent(owner, player, rs, context.island, domain)) {
                    throw new IllegalStateException("A5 player session changed before early body");
                }
                if (state.petDemandUntil != Long.MIN_VALUE && (state.petDemandUntil >= MainClock.tick() || state.petMiss != null)) {
                    RegionScheduler.publishPetMiss(state, player, rs, context.island);
                }
                ParallelProcessor.tickEntityVanillaGuarded(rs.level, player, true);
                if (!context.serverPlayerTickEntered) requireSkippedByMod(player);
                complete = true;
            }
        } catch (Throwable thrown) {
            // Close the global gate before TURN/session cleanup so no peer starts after a partial body.
            failure = publishFatalFailure(thrown);
        }
        try {
            if (turnInstalled) {
                if (TURN.get() != context) {
                    throw new IllegalStateException("A5 early turn context was replaced before cleanup");
                }
                leaveTurn();
            }
        } catch (Throwable cleanup) {
            failure = publishFatalFailure(FailStops.mergeFailure(failure, cleanup));
        }

        if (failure == null
                && (replayDisposition == ReplayDisposition.LIFECYCLE_HANDOFF
                || replayDisposition == ReplayDisposition.PACKET_HANDOFF)) {
            try {
                synchronized (state) {
                    if (state.mainDisconnectPending) {
                        replayDisposition = ReplayDisposition.DISCONNECT;
                    } else if (!schedulePacketPrefixMainHandoffLocked(state, player, permit)) {
                        throw new IllegalStateException(
                                "A5 packet lifecycle cut could not publish its owed Main body");
                    } else {
                        MAIN_FALLBACKS.increment();
                    }
                }
            } catch (Throwable completionFailure) {
                failure = publishFatalFailure(completionFailure);
            }
        }

        if (failure == null && (complete || context.packetsOnly
                && replayDisposition == ReplayDisposition.CONTINUE_ENTITY)) {
            try {
                if (context.packetsOnly) {
                    schedulePendingMainIngressHandoff(state, player);
                } else if (owner.kind() == IslandPlayerTurnSession.PlayerKind.CARPET) {
                    completeCarpetCombinedSuccess(state, player, permit);
                } else {
                    publishRealEarlySuccess(
                            new PendingLate(state, player, player.connection, owner, permit), context.island);
                }
            } catch (Throwable completionFailure) {
                failure = publishFatalFailure(completionFailure);
            }
        }
        if (failure != null) {
            failure = publishFatalFailure(failure);
            try {
                if (bodyEntered) {
                    state.session.containIslandFailure(permit);
                } else if (state.session.containIslandReplayFailure(permit)
                        != IslandPlayerTurnSession.AfterBodyResult.CONTAINED_NO_MAIN_FALLBACK) {
                    IslandPlayerTurnSession.View view = state.session.view();
                    if (!view.ledger().hasTerminal() || view.ledger().lastTerminalToken() != permit.turnToken()) {
                        Optional<IslandPlayerTurnSession.MainFallback<InboundPacket>> rollback =
                                state.session.tryMoveToMainFallback(permit);
                        if (rollback.isEmpty() || !state.session.cancelMainFallbackBeforeBody(rollback.get())) {
                            throw new IllegalStateException("A5 failed replay could not contain its exact claim");
                        }
                    }
                }
            } catch (Throwable cleanup) {
                failure = publishFatalFailure(FailStops.mergeFailure(failure, cleanup));
            }
            try {
                state.eligible = false;
                FAILURES.increment();
            } catch (Throwable cleanup) {
                failure = publishFatalFailure(FailStops.mergeFailure(failure, cleanup));
            }
            FailStops.rethrow(publishFatalFailure(failure));
        }
    }

    /** Verifies a skipped {@code ServerPlayer.tick} was cancelled by another mod, not by a Fabrolia tick lease. */
    private static void requireSkippedByMod(ServerPlayer player) {
        EntityTickLease lease = ((ParallelProcessor.TickGuard) player).fabrolia$tickLease();
        if (lease.isArrivalPending() || lease.get() != null) {
            throw new IllegalStateException("A5 turn of a player that is not free to tick");
        }
    }

    /** Caller holds state. True when the unit head already cut this owner's packets for {@code token}. */
    private static boolean headCutLocked(PlayerState state, IslandPlayerTurnSession.OwnerStamp owner, long token) {
        return state.headOwner == owner && state.headToken == token;
    }

    private static boolean headTurnOf(PlayerState state, Object player, Object listener, long l) {
        return state.headOwner != null && state.headL == l && state.headOwner.playerIdentity() == player
                && state.headOwner.listenerIdentity() == listener;
    }

    /** One player's head-cut packets, ordered by oldest remaining arrival. */
    private static final class HeadPackets implements Comparable<HeadPackets> {
        final PlayerState state;
        final IslandPlayerTurnSession.OwnerStamp owner;
        IslandPlayerTurnSession.PacketEnvelope<InboundPacket> next;

        HeadPackets(PlayerState state, IslandPlayerTurnSession.OwnerStamp owner) {
            this.state = state;
            this.owner = owner;
        }

        boolean advance() {
            next = state.session.peekPacket();
            return next != null && Long.compareUnsigned(next.sequence(), state.headCutoff) <= 0;
        }

        @Override
        public int compareTo(HeadPackets other) {
            return Long.compare(next.packet().arrival(), other.next.packet().arrival());
        }
    }

    /**
     * Vanilla's pre-tick packet phase at the head of {@code island}'s unit: replays queued packets in
     * arrival order before functions, scheduled ticks, block events, or entities. Cut once per unit;
     * packets known to require Main stay queued for {@link #tryRunEarly}. A refusal inside a
     * reserved turn hands the packet, suffix and owed tick to Main together.
     */
    static void replayHeadPackets(RegionizedServer rs, IslandRegistry.PIsland island) {
        if (island.playerStates.isEmpty() || !enabledForAsync(rs)) return;
        long token = island.domain.nextTickToken();
        PriorityQueue<HeadPackets> waiting = null;
        for (PlayerState state : island.playerStates) {
            HeadPackets packets = cutHeadPackets(state, island, token);
            if (packets == null) continue;
            if (waiting == null) waiting = new PriorityQueue<>();
            waiting.add(packets);
        }
        if (waiting == null) return;
        RegionWorkerThread worker = (RegionWorkerThread) Thread.currentThread();
        while (!waiting.isEmpty()) {
            RegionScheduler.throwWorkerFailureIfAny();
            HeadPackets packets = waiting.poll();
            boolean replayed;
            worker.beforeLevelTick = true;
            try {
                replayed = replayHeadPacket(packets, rs, island, token);
            } finally {
                worker.beforeLevelTick = false;
            }
            if (replayed && packets.advance()) waiting.add(packets);
        }
    }

    /** Returns null when the player is not ISLAND_READY here, has no packets, or was already cut. */
    private static HeadPackets cutHeadPackets(PlayerState state, IslandRegistry.PIsland island, long token) {
        HeadPackets packets;
        synchronized (state) {
            IslandPlayerTurnSession.OwnerStamp owner = state.session.ownerInPhase(
                    phase -> phase == IslandPlayerTurnSession.Phase.ISLAND_READY);
            if (owner == null || owner.islandIdentity() != island || owner.domainIdentity() != island.domain
                    || headCutLocked(state, owner, token)) {
                return null;
            }
            long l = island.domain.unitGameTime;
            Object player = owner.playerIdentity();
            Object listener = owner.listenerIdentity();
            state.headOpenedAtMainLoop = OrderIds.islandsOnMainClock()
                    && (state.headOpenedAtMainLoop && headTurnOf(state, player, listener, l)
                    || state.loopOpenPlayer == player && state.loopOpenListener == listener
                    && (state.loopOpenL == l || state.earlierLoopOpens.contains(l)));
            state.headOwner = owner;
            state.headToken = token;
            state.headL = l;
            state.headCutoff = state.session.lastPacketSequence();
            packets = new HeadPackets(state, owner);
        }
        return packets.advance() ? packets : null;
    }

    /** Replays one head packet as a packet-only turn; returns false if it (and its tail) stays queued. */
    private static boolean replayHeadPacket(HeadPackets packets, RegionizedServer rs,
                                            IslandRegistry.PIsland island, long token) {
        PlayerState state = packets.state;
        IslandPlayerTurnSession.OwnerStamp owner = packets.owner;
        ServerPlayer player = (ServerPlayer) owner.playerIdentity();
        if (!stillCurrent(owner, player, rs, island, island.domain)
                || rs.islandOwnerOfChunk(player.chunkPosition().pack()) != island
                || !eligible(player, rs.level, owner.kind())
                // Inspect the held stack and the placement site only inside the reserved packet turn.
                || !(packets.next.packet().packet() instanceof ServerboundUseItemOnPacket)
                && AsyncIslandPacketPolicy.requiresMainInteraction(packets.next.packet().packet(), player, island)) {
            return false;
        }
        Optional<IslandPlayerTurnSession.EarlyPermit<InboundPacket>> reserved;
        synchronized (state) {
            if (hasOwnerAdmissionCutLocked(state) || state.mainExecutionLeases != 0
                    || handoffOwnsCurrentEntityOrdinalLocked(state) || sourceServedCurrentOrdinalLocked(state)
                    || hasHadTheUnitsTickLocked(state)) {
                return false;
            }
            reserved = state.session.tryReserveEarly(owner, token, packets.next.sequence());
        }
        if (reserved.isEmpty()) return false;
        TurnContext context = new TurnContext(state, player, island, owner, reserved.get(), false);
        context.packetsOnly = true;
        runReservedTurn(context, rs);
        return true;
    }

    private static void publishRealEarlySuccess(PendingLate pending, IslandRegistry.PIsland island) {
        synchronized (pending.state) {
            RegionScheduler.commitSuccessIfHealthy(() -> {
                if (pending.state.pendingRealLate != null
                        || !pending.state.session.completeRealEarly(pending.permit)) {
                    throw new IllegalStateException("real-player A5 early half did not publish");
                }
                pending.state.pendingRealLate = pending;
                island.pendingPlayerLate.add(pending);
                REAL_EARLY.increment();
            });
        }
    }

    /**
     * Debug fault injector ({@code regions debug softcutlate <player> [mode]} under
     * {@code -Dfabrolia.debugCommands=true}): triggers a lifecycle cut between a player's early and
     * late halves (worker, main*, or foreign* modes).
     */
    private record DebugSoftCut(ServerPlayer player, String mode) {}

    private static final AtomicReference<DebugSoftCut> DEBUG_SOFT_CUT_BEFORE_LATE = new AtomicReference<>();

    public static void armDebugSoftCutBeforeLate(ServerPlayer player, String mode) {
        Objects.requireNonNull(player, "player");
        if (!Set.of("worker", "main", "mainfar", "mainfarslow", "mainisland", "maindim",
                "maindisconnect", "foreignfar", "foreigndisconnect").contains(mode)) {
            throw new IllegalArgumentException("unknown softcutlate mode " + mode);
        }
        DEBUG_SOFT_CUT_BEFORE_LATE.set(new DebugSoftCut(player, mode));
    }

    private static void runDebugSoftCutBeforeLate(IslandRegistry.PIsland island) {
        DebugSoftCut armed = DEBUG_SOFT_CUT_BEFORE_LATE.get();
        if (armed == null) return;
        ServerPlayer target = armed.player();
        boolean queued = false;
        for (PendingLate pending : island.pendingPlayerLate) {
            if (pending.player == target) {
                queued = true;
                break;
            }
        }
        if (!queued || !DEBUG_SOFT_CUT_BEFORE_LATE.compareAndSet(armed, null)) return;
        String mode = armed.mode();
        Runnable body = () -> {
            LOGGER.warn("[softcutlate] running {} for {} on {} before its late half "
                    + "(debug injector)", mode, target.getScoreboardName(), Thread.currentThread().getName());
            if (mode.equals("maindisconnect")) {
                target.connection.disconnect(Component.literal("softcutlate"));
                return;
            }
            if (mode.equals("foreigndisconnect")) {
                target.connection.onDisconnect(new DisconnectionDetails(Component.literal("softcutlate")));
                return;
            }
            ServerLevel destinationLevel = target.level();
            if (mode.equals("maindim")) {
                for (ServerLevel candidate : target.level().getServer().getAllLevels()) {
                    if (candidate != target.level()) {
                        destinationLevel = candidate;
                        break;
                    }
                }
            }
            ServerPlayer other = null;
            for (ServerPlayer candidate : target.level().players()) {
                if (candidate != target) {
                    other = candidate;
                    break;
                }
            }
            Vec3 destination = mode.equals("mainisland") && other != null ? other.position()
                    : mode.startsWith("mainfar") || mode.equals("foreignfar")
                    ? target.position().add(10000.0, 0.0, 0.0)
                    : mode.equals("maindim") ? new Vec3(0.5, 120.0, 0.5)
                    : target.position();
            target.teleport(new TeleportTransition(destinationLevel, destination, Vec3.ZERO,
                    target.getYRot(), target.getXRot(), Set.of(), TeleportTransition.DO_NOTHING));
        };
        if (mode.equals("worker")) {
            body.run();
            return;
        }
        RegionizedServer runtime = RegionScheduler.forLevel(target.level());
        if (mode.startsWith("foreign")) {
            MinecraftServer server = target.level().getServer();
            server.execute(() -> {
                boolean took = IslandCommands.quiesceAllExcept(null);
                try {
                    body.run();
                } finally {
                    if (took) IslandCommands.releaseAllExcept();
                }
            });
            IslandCommands.routeFencedIslandBody(runtime, island, "softcutlate " + mode, () -> {
                LOGGER.warn("[softcutlate] routed no-op body of {} on {}", mode,
                        Thread.currentThread().getName());
                return true;
            });
            return;
        }
        IslandCommands.routeFencedIslandBody(runtime, island, "softcutlate " + mode, () -> {
            body.run();
            return true;
        });
        if (mode.equals("mainisland") || mode.equals("mainfarslow")) {
            // Hold open so the destination's pass meets the player before this island closes the turn.
            LockSupport.parkNanos(150_000_000L);
        }
    }

    /** Late real-player listener slot: after BEs, before final chunk snapshots. */
    public static void runLate(IslandRegistry.PIsland island) {
        if (island == null) return;
        if (DEBUG_SOFT_CUT_BEFORE_LATE.get() != null) runDebugSoftCutBeforeLate(island);
        while (RegionScheduler.callSuccessBooleanIfHealthy(() -> runOneLateBody(island))) {
            // One admitted body each: after a fatal failure elsewhere the next token stays queued.
        }
    }

    private static boolean runOneLateBody(IslandRegistry.PIsland island) {
            PendingLate pending = island.pendingPlayerLate.poll();
            if (pending == null) return false;
            if (ClockTrace.ENABLED) ClockTrace.playerLate(island);
            long turnL = IslandClock.contextTime();
            pending.state.lastIslandTurnL = turnL;
            boolean immutableLateAuthority;
            boolean lifecycleCut;
            boolean hardLifecycleCut;
            boolean deathLateAuthority;
            long deathLateLifecycleEpoch;
            boolean softLateAuthority;
            boolean softLateEpochAdvance;
            boolean mainLateTransfer;
            boolean trackingReleased;
            String softCutLegs = null;
            synchronized (pending.state) {
                pending.state.islandListeners.remove(turnL);
                if (pending.state.lateSkips != null && !pending.state.lateSkips.isEmpty()) {
                    // Island ran a turn that Main's wait had already timed out on.
                    int before = pending.state.lateSkips.size();
                    if (pending.state.lateSkips.removeIf(m -> m.l() == turnL)) {
                        int removed = before - pending.state.lateSkips.size();
                        SKIP_LATE_ISLAND_RAN.add(removed);
                        SKIP_LATE_OPEN.add(-removed);
                        long main = MainClock.tick();
                        if (main != Long.MIN_VALUE) SKIP_LATE_MAX_TICKS.accumulateAndGet(main - turnL, Math::max);
                    }
                }
                LateSlotRoute route = lateSlotRouteLocked(pending, island);
                immutableLateAuthority = route.immutableLateAuthority();
                lifecycleCut = route.lifecycleCut();
                hardLifecycleCut = route.hardLifecycleCut();
                deathLateAuthority = route.deathLateAuthority();
                deathLateLifecycleEpoch = route.deathLateLifecycleEpoch();
                softLateEpochAdvance = route.softLateEpochAdvance();
                softLateAuthority = route.softLateAuthority();
                mainLateTransfer = route.mainLateTransfer();
                trackingReleased = pending.trackingReleasedToMainLate;
                pending.sourceListenerSelected = !mainLateTransfer;
                if (mainLateTransfer) {
                    softCutLegs = softLateCutLegsLocked(pending, island, immutableLateAuthority,
                            route.softLive(), route.onSourceIsland());
                }
            }
            if (!immutableLateAuthority) {
                throw failPendingLateBeforeListener(pending,
                        "A5 late entry violated immutable PendingLate authority",
                        "A5 invalid PendingLate containment rejected its exact permit");
            }
            if (trackingReleased && !mainLateTransfer) {
                throw failPendingLateBeforeListener(pending,
                        "A5 late slot left the Main transfer its tracking snapshot released",
                        "A5 released PendingLate containment rejected its exact permit");
            }
            if (lifecycleCut && !deathLateAuthority && !softLateAuthority && !mainLateTransfer) {
                throw failPendingLateBeforeListener(pending,
                        "A5 lifecycle transition with a pending disconnect could not "
                                + "preserve the required listener tick",
                        "A5 disconnecting lifecycle cut could not close PendingLate");
            }
            if (mainLateTransfer) {
                LOGGER.warn("A5 hands the owed listener tick of {} to Main after a {} "
                                + "lifecycle cut between its early and late half: {}",
                        pending.player.getScoreboardName(), hardLifecycleCut ? "hard" : "soft", softCutLegs);
            }
            if (pending.owner.islandIdentity() != island || isCarpetFake(pending.player)) {
                throw failPendingLateBeforeListener(pending,
                        "A5 late entry targeted the wrong island/player kind",
                        "A5 wrong-owner PendingLate containment rejected its exact permit");
            }
            RegionizedServer rs = mainLateTransfer ? null : RegionScheduler.forLevel(pending.player.level());
            boolean currentForLate = mainLateTransfer
                    || (deathLateAuthority
                    ? stillCurrentForDeathLate(pending.owner, pending.player,
                    pending.listener, rs, island, island.domain, deathLateLifecycleEpoch)
                    : softLateAuthority
                    ? stillCurrent(pending.owner, pending.player, rs, island, island.domain, softLateEpochAdvance)
                    : stillCurrent(pending.owner, pending.player, rs, island, island.domain));
            if (!currentForLate
                    || !mainLateTransfer && pending.player.connection != pending.listener
                    || !pending.state.session.beginRealLate(pending.permit)) {
                throw failPendingLateBeforeListener(pending,
                        "A5 real-player session changed before late listener",
                        "A5 stale PendingLate containment rejected its exact permit");
            }
            TurnContext context = mainLateTransfer ? null
                    : new TurnContext(pending.state, pending.player, island, pending.owner, pending.permit, true);
            Throwable failure = null;
            boolean postPhysicsHandoff = deathLateAuthority || mainLateTransfer;
            try {
                if (TURN.get() != null) throw new IllegalStateException("nested A5 late turn");
                if (mainLateTransfer) {
                    handOwedListenerTickToMain(pending);
                } else {
                    enterTurn(context);
                    // Run the full listener.tick (ack/keepalive/tickPlayer/doTick/cooldowns) on the island;
                    // Connection.tick skips this listener call while island-owned.
                    MinecraftServer server = pending.player.level().getServer();
                    if (server == null) {
                        throw new IllegalStateException("A5 late listener lost its server");
                    }
                    int turnTick = server.getTickCount();
                    synchronized (pending.state) {
                        pending.state.lastIslandListenerServerTick = turnTick;
                        pending.state.lastIslandListenerPlayer = pending.player;
                    }
                    tickListenerAsConnectionLoop(pending.state, pending.listener, turnTick, pending.unitL, () -> {
                        runUnderConnectionLoop(pending.listener, pending.listener::tick);
                    });
                    // Complete tick-local departure before post-physics source tracking sees the live player.
                    NetherPortalTransfers.completeTickLocalDeparture(pending.player);
                    if (!deathLateAuthority) {
                        // Publish player motion after doTick physics consumes any Lunge impulse under LATE_RUNNING.
                        IslandEntityTracking.PostPhysicsResult publication =
                                IslandEntityTracking.publishPendingRealPlayerAfterPhysics(pending, island);
                        if (publication == IslandEntityTracking.PostPhysicsResult.INVALID) {
                            throw new IllegalStateException(
                                    "A5 post-physics player publication violated exact ownership");
                        }
                        postPhysicsHandoff = publication == IslandEntityTracking.PostPhysicsResult.HANDOFF;
                    }
                }
            } catch (Throwable thrown) {
                failure = publishFatalFailure(thrown);
                try {
                    NetherPortalTransfers.abortTickLocalTransfers();
                } catch (Throwable cleanup) {
                    failure = publishFatalFailure(FailStops.mergeFailure(failure, cleanup));
                }
            }
            try {
                if (TURN.get() != null) leaveTurn();
            } catch (Throwable cleanup) {
                failure = publishFatalFailure(FailStops.mergeFailure(failure, cleanup));
            }
            if (failure == null) {
                try {
                    completeRealLateSuccess(pending, postPhysicsHandoff);
                } catch (Throwable completionFailure) {
                    failure = publishFatalFailure(completionFailure);
                }
            }
            if (failure != null) {
                failure = publishFatalFailure(failure);
                try {
                    failure = cleanupKnownListenerFailureState(pending.player, failure);
                    failure = publishFatalFailure(failure);
                } catch (Throwable cleanup) {
                    failure = publishFatalFailure(FailStops.mergeFailure(failure, cleanup));
                }
                try {
                    pending.state.session.containIslandFailure(pending.permit);
                } catch (Throwable cleanup) {
                    failure = publishFatalFailure(FailStops.mergeFailure(failure, cleanup));
                }
                try {
                    synchronized (pending.state) {
                        pending.state.eligible = false;
                        pending.state.lifecycleInvalidated = true;
                    }
                    FAILURES.increment();
                } catch (Throwable cleanup) {
                    failure = publishFatalFailure(FailStops.mergeFailure(failure, cleanup));
                }
                FailStops.rethrow(publishFatalFailure(failure));
            }
            return true;
    }

    static final LongAdder MAIN_LATE_TRANSFERS = new LongAdder();
    private static final boolean DEBUG_LATE_TRANSFER_LOG = Boolean.getBoolean("fabrolia.debugCommands");

    /** Hands an owed listener tick to Main's ordered ingress when the source island can no longer run it. */
    private static void handOwedListenerTickToMain(PendingLate pending) {
        ServerGamePacketListenerImpl listener = pending.listener;
        MinecraftServer server = listenerConnectionAccess(listener).fabrolia$getServer();
        int turnTick = server.getTickCount();
        ListenerTurnAdmission admission = beginListenerOutsideLoop(pending.state, listener, turnTick, pending.unitL);
        synchronized (pending.state) {
            PlayerState state = pending.state;
            ServerPlayer current = listener.player;
            if (transferredListenerTickOwed(state.listenerGate == listener,
                    state.mainDisconnectPending && state.deferredPhysicalDisconnect == null,
                    current != null && current.connection == listener)) {
                state.lastIslandListenerServerTick = turnTick;
                state.lastIslandListenerPlayer = current;
                if (admission != ListenerTurnAdmission.SKIP) {
                    queueTransferredLateLocked(pending);
                    pending.mainListenerAdmission = admission;
                    pending.mainListenerServerTick = turnTick;
                }
            }
            if (pending.mainListenerAdmission == null && pending.mainListenerMarker != null) {
                if (!state.mainIngress.removeFirstOccurrence(pending.mainListenerMarker)) {
                    throw new IllegalStateException("A5 unentered transferred listener lost its FIFO marker");
                }
                pending.mainListenerMarker = null;
            }
        }
        MAIN_LATE_TRANSFERS.increment();
        MainFallbackStats.HANDOFFS.increment("lifecycle cut between halves");
    }

    /** Reserves the old late slot ahead of any newly visited destination ordinals. */
    private static void queueTransferredLateLocked(PendingLate pending) {
        if (pending.mainListenerMarker != null) return;
        InboundPacket marker = InboundPacket.listenerTick(pending.listener, () -> replayTransferredLate(pending));
        enqueueMainIngressLocked(pending.state, pending.listener, marker);
        pending.mainListenerMarker = marker;
    }

    private static void replayTransferredLate(PendingLate pending) {
        PlayerState state = pending.state;
        ListenerTurnAdmission admission;
        synchronized (state) {
            admission = pending.mainListenerAdmission;
            if (state.pendingRealLate != pending || pending.mainListenerMarker == null || admission == null) {
                throw new IllegalStateException("A5 transferred listener lost its exact late slot");
            }
        }
        if (DEBUG_LATE_TRANSFER_LOG) {
            LOGGER.warn("[softcutlate] owed listener tick of {} runs on {}",
                    pending.listener.player.getScoreboardName(), Thread.currentThread().getName());
        }
        runUnderConnectionLoop(pending.listener, pending.listener::tick);
        finishListenerOutsideLoop(state, pending.listener, pending.mainListenerServerTick,
                pending.unitL, admission);

        DeferredPhysicalDisconnect disconnect;
        synchronized (state) {
            state.pendingRealLate = null;
            pending.mainListenerMarker = null;
            disconnect = state.deferredPhysicalDisconnect;
        }
        if (disconnect != null) disconnect.publish();
    }

    /**
     * Shared late-slot routing decision read under state lock by both {@link #runOneLateBody} and the tracking
     * snapshot.
     */
    record LateSlotRoute(boolean immutableLateAuthority, boolean lifecycleCut,
                         boolean hardLifecycleCut, boolean deathLateAuthority,
                         long deathLateLifecycleEpoch, boolean softLateEpochAdvance,
                         boolean softLive, boolean onSourceIsland,
                         boolean softLateAuthority, boolean mainLateTransfer) {}

    /** Caller holds {@code pending.state}. Pure read shared by the late slot and tracking snapshot. */
    static LateSlotRoute lateSlotRouteLocked(PendingLate pending, IslandRegistry.PIsland island) {
        if (!Thread.holdsLock(pending.state)) {
            throw new IllegalStateException("A5 late-slot route without state lock");
        }
        boolean immutableLateAuthority = pending.state.pendingRealLate == pending
                && pendingRealPlayerBeforeLateInvariantLocked(pending, island);
        // Retained physical disconnect has not started teardown; this entered turn still owes its listener slot.
        boolean disconnectWithoutLate = pending.state.mainDisconnectPending
                && pending.state.deferredPhysicalDisconnect == null;
        boolean lifecycleCut = pending.state.lifecycleInvalidated
                || pending.state.auditedLifecycleMutationPending
                || pending.state.hardLifecycleExitPending
                || disconnectWithoutLate;
        boolean hardLifecycleCut = pending.state.hardLifecycleExitPending || disconnectWithoutLate;
        boolean deathLateAuthority = immutableLateAuthority
                && hardLifecycleCut
                && pendingDeathLateAuthorityLocked(pending, island);
        // Same-level teleport/mount/dismount after early half is soft: run listener tick here, then hand off
        // post-physics.
        boolean softLateEpochAdvance = pending.state.auditedLifecycleMutationPending
                && !pending.state.hardLifecycleExitPending;
        boolean softCut = lifecycleCut && !hardLifecycleCut;
        boolean softLive = softCut && IslandEntityTracking.pendingRealPlayerSoftLateLiveLocked(pending, island);
        boolean onSourceIsland = softCut && onSourceIslandForLate(pending.player, island);
        boolean softLateAuthority = softLateAuthority(immutableLateAuthority, lifecycleCut,
                hardLifecycleCut, softLive, onSourceIsland, pending.player.isRemoved());
        boolean mainLateTransfer = pending.mainListenerMarker != null
                || mainLateTransfer(immutableLateAuthority, lifecycleCut,
                deathLateAuthority, softLateAuthority, disconnectWithoutLate);
        return new LateSlotRoute(immutableLateAuthority, lifecycleCut, hardLifecycleCut,
                deathLateAuthority, pending.state.deathLateLifecycleEpoch, softLateEpochAdvance,
                softLive, onSourceIsland, softLateAuthority, mainLateTransfer);
    }

    /** Tracking snapshots that released a cut self tracker to a Main late transfer. */
    static final LongAdder LATE_TRACKING_RELEASES = new LongAdder();
    /**
     * Subset of {@link #LATE_TRACKING_RELEASES} whose successor tracker was already re-attached on the source island.
     */
    static final LongAdder LATE_RELEASED_SUCCESSORS_ON_SOURCE = new LongAdder();
    /** Main tracking calls that kept a self tracker on the island behind a retained physical disconnect. */
    static final LongAdder RETAINED_DISCONNECT_ISLAND_KEEPS = new LongAdder();
    /** Tracking calls stopped by {@link #retainedDisconnectShieldsLocked}. */
    static final LongAdder RETAINED_DISCONNECT_SHIELD_STOPS = new LongAdder();

    /**
     * Caller holds state (and tracker if any). Releases a cut self tracker to a Main late transfer
     * only when the bound generation ended (hard lifecycle cut or retirement receipt); otherwise
     * leaves broken cadence as a fail-stop.
     */
    static boolean releaseTrackingToMainLateLocked(PendingLate pending, IslandRegistry.PIsland island) {
        if (!Thread.holdsLock(pending.state)) {
            throw new IllegalStateException("A5 late tracking release without state lock");
        }
        LateSlotRoute route = lateSlotRouteLocked(pending, island);
        if (!route.mainLateTransfer()) return false;
        if (!route.hardLifecycleCut() && !pending.state.trackingPublication.retiredGeneration(pending.owner)) {
            return false;
        }
        if (!pending.trackingReleasedToMainLate) {
            pending.trackingReleasedToMainLate = true;
            LATE_TRACKING_RELEASES.increment();
        }
        return true;
    }

    /** True when an intact PendingLate closes without a body and transfers its listener tick to Main. */
    static boolean mainLateTransfer(boolean immutableLateAuthority, boolean lifecycleCut,
                                    boolean deathLateAuthority, boolean softLateAuthority,
                                    boolean disconnectPending) {
        return immutableLateAuthority && lifecycleCut
                && !deathLateAuthority && !softLateAuthority && !disconnectPending;
    }

    static boolean transferredListenerTickOwed(boolean listenerGateCurrent, boolean disconnectPending,
                                               boolean listenerPlayerBound) {
        return listenerGateCurrent && !disconnectPending && listenerPlayerBound;
    }

    /** Logger matching vanilla's connection loop. */
    private static final Logger CONNECTION_LOOP_LOGGER = LoggerFactory.getLogger(ServerConnectionListener.class);

    /**
     * Runs a listener tick with vanilla connection-loop error handling: logs and disconnects network
     * clients on ordinary exceptions, while crashing on memory connections and Carpet fakes.
     */
    public static void runUnderConnectionLoop(ServerGamePacketListenerImpl listener, Runnable tick) {
        VanillaOutcome<Void> outcome = new VanillaOutcome<>();
        outcome.run(tick);
        Exception failure = outcome.failure();
        if (failure == null) return;
        Throwable cleanup = cleanupKnownListenerFailureState(listener.player, null);
        if (cleanup != null) FailStops.<RuntimeException>rethrow(cleanup);
        if (isCarpetFake(listener.player)) outcome.get();
        ServerCommonPacketListenerAccessor access = listenerConnectionAccess(listener);
        Connection connection = access.fabrolia$getConnection();
        if (connection.isMemoryConnection()) {
            throw new ReportedException(CrashReport.forThrowable(failure, "Ticking memory connection"));
        }
        CONNECTION_LOOP_LOGGER.warn("Failed to handle packet for {}",
                connection.getLoggableAddress(access.fabrolia$getServer().logIPs()), failure);
        Component reason = Component.literal("Internal server error");
        connection.send(new ClientboundDisconnectPacket(reason),
                PacketSendListener.thenRun(() -> connection.disconnect(reason)));
        connection.setReadOnly();
    }

    private enum ListenerTurnAdmission { UNCHECKED, OPEN, OPEN_AT_LOOP, SKIP }

    private static ServerCommonPacketListenerAccessor listenerConnectionAccess(
            ServerGamePacketListenerImpl listener) {
        return (ServerCommonPacketListenerAccessor) listener;
    }

    /**
     * Runs a listener tick outside the connection loop with vanilla's pre/post connection checks
     * (reading the connection directly so config-switch listeners still tick).
     */
    private static boolean tickListenerAsConnectionLoop(PlayerState state, ServerGamePacketListenerImpl listener,
                                                        int turnTick, long unitL, Runnable tick) {
        ListenerTurnAdmission admission = beginListenerOutsideLoop(state, listener, turnTick, unitL);
        if (admission == ListenerTurnAdmission.SKIP) return false;
        tick.run();
        finishListenerOutsideLoop(state, listener, turnTick, unitL, admission);
        return true;
    }

    private static ListenerTurnAdmission beginListenerOutsideLoop(PlayerState state,
            ServerGamePacketListenerImpl listener, int turnTick, long unitL) {
        synchronized (state) {
            if (mainRanListenerAheadLocked(state, unitL)) return ListenerTurnAdmission.SKIP;
        }
        if (!CLOSED_LISTENER_SKIP) return ListenerTurnAdmission.UNCHECKED;
        Connection connection = listenerConnectionAccess(listener).fabrolia$getConnection();
        synchronized (state) {
            ServerPlayer player = listener.player;
            state.listenerTurnTick = turnTick;
            state.listenerTurnL = unitL;
            state.listenerTurnPlayer = player;
            boolean anchored = OrderIds.islandsOnMainClock();
            boolean sameConnection = state.loopOpenPlayer == player && state.loopOpenListener == listener;
            boolean latestOpen = sameConnection
                    && (anchored ? state.loopOpenL == unitL : state.loopOpenTick == turnTick);
            boolean earlierOpen = anchored && sameConnection && state.earlierLoopOpens.remove(unitL);
            boolean retainedOpen = anchored && state.headOpenedAtMainLoop && headTurnOf(state, player, listener, unitL);
            if (retainedOpen) state.headOpenedAtMainLoop = false;
            PendingLate pending = state.pendingRealLate;
            if (pending != null && pending.player == player && pending.listener == listener
                    && pending.unitL == unitL && pending.permit.openedAtMainLoop) {
                retainedOpen = true;
                pending.permit.openedAtMainLoop = false;
            }
            // Consume exact receipts without clearing a newer Main observation on a lagging turn.
            if (latestOpen) {
                state.loopOpenL = NO_UNIT_TICK;
                state.loopOpenTick = Integer.MIN_VALUE;
            }
            if (connection.isConnected()) {
                state.connectedThroughPlayer = null;
                return ListenerTurnAdmission.OPEN;
            }
            if (latestOpen || earlierOpen || retainedOpen) {
                CLOSED_LISTENER_AFTER_LOOP.increment();
                return ListenerTurnAdmission.OPEN_AT_LOOP;
            }
            CLOSED_LISTENER_SKIPS.increment();
            return ListenerTurnAdmission.SKIP;
        }
    }

    /**
     * Only reconcile per-tick counts when not overloaded behind Main; otherwise a player stalls
     * after a ride or teleport, and what a mount skips and a dismount repeats cancel out.
     */
    private static boolean keepsUpWithMain(long l) {
        return MainClock.tick() - l < MainClock.OVERLOAD_LAG;
    }

    /** State lock, island unit: true when the player already ran this unit's tick (on another island or Main). */
    private static boolean hasHadTheUnitsTickLocked(PlayerState state) {
        long l = IslandClock.contextTime();
        long had = Math.max(state.lastIslandTurnL, state.lastEntityOrdinalL);
        return l != NO_UNIT_TICK && l <= had && had <= MainClock.tick()
                && OrderIds.islandsOnMainClock() && keepsUpWithMain(l);
    }

    /** State lock: true when Main's connection tick already ran the listener tick for {@code unitL}. */
    static boolean mainRanListenerAheadLocked(PlayerState state, long unitL) {
        return state.mainListeners.contains(unitL) && OrderIds.islandsOnMainClock() && keepsUpWithMain(unitL);
    }

    /**
     * Physical Main right after respawn: if Main's connection tick already ran for this tick, hold the new player for
     * the next tick.
     */
    public static void noteRespawn(ServerPlayer old) {
        if (!enabledForAsync() || physicalMain(old) != MinecraftThreadCheck.YES
                || !(old.connection instanceof AsyncIslandListenerAccess access)) return;
        PlayerState state = access.fabrolia$asyncIslandPlayerState();
        if (state == null) return;
        synchronized (state) {
            long t = MainClock.tick();
            if (!state.mainListeners.contains(t) || listenerTickQueuedLocked(state)) return;
            state.handoffSourceL = t;
            state.handoffSourceMainL = t;
        }
    }

    private static void finishListenerOutsideLoop(PlayerState state, ServerGamePacketListenerImpl listener,
                                                  int turnTick, long unitL, ListenerTurnAdmission admission) {
        if (admission != ListenerTurnAdmission.OPEN) return;
        Connection connection = listenerConnectionAccess(listener).fabrolia$getConnection();
        synchronized (state) {
            if (!connection.isConnected()) {
                CLOSED_LISTENER_CLOSED_DURING.increment();
                return;
            }
            if (state.listenerTurnPlayer == listener.player
                    && (!OrderIds.islandsOnMainClock() || unitL == MainClock.tick())) {
                // Never latch a later Main tick if the listener spanned ticks.
                state.connectedThroughTick = turnTick;
                state.connectedThroughPlayer = listener.player;
            }
        }
    }

    /**
     * Physical Main before its connection loop of T: bounded wait ({@link PlayerTickOrder#WAIT_NANOS})
     * for active islands holding closed-channel players so their entity body of T runs before the loop
     * removes them.
     */
    public static void awaitClosedPlayerTurns(MinecraftServer server) {
        if (!CLOSED_LISTENER_SKIP || server == null) return;
        long t = MainClock.tick();
        if (t == Long.MIN_VALUE) return;
        List<IslandRegistry.PIsland> islands = null;
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            ServerGamePacketListenerImpl listener = player.connection;
            if (listener == null || player.hasDisconnected()) continue;
            Connection connection = ((ServerCommonPacketListenerAccessor) listener).fabrolia$getConnection();
            if (connection.isConnected()) continue;
            PlayerState state = ((AsyncIslandListenerAccess) listener).fabrolia$asyncIslandPlayerState();
            IslandRegistry.PIsland island = state == null ? null : state.listedIsland;
            if (island == null || island.retired || island.logicalTick >= t) continue;
            if (island.logicalTick < t - PlayerTickOrder.ACTIVE_TICKS) {
                CLOSED_TURN_LAGGING.increment();
                continue;
            }
            if (islands == null) islands = new ArrayList<>(2);
            if (!islands.contains(island)) islands.add(island);
        }
        if (islands == null) return;
        if (RegionWorkerPool.currentThreadCausalOwnerOrNull() != null
                || IslandCommands.fenceWindowHeld() || IslandCommands.mainHoldsAnyClaim()) {
            CLOSED_TURN_SKIPS.increment();
            return;
        }
        long start = System.nanoTime();
        long deadline = start + PlayerTickOrder.WAIT_NANOS;
        CLOSED_TURN_WAITS.increment();
        while (closedTurnPending(islands, t)) {
            if (System.nanoTime() - deadline > 0 || !RegionScheduler.poolRunning()) {
                CLOSED_TURN_TIMEOUTS.increment();
                break;
            }
            RegionScheduler.throwWorkerFailureIfAny();
            IslandCommands.drainMainChunkServices();
            RegionScheduler.drainMainSyncOutOfPhase();
            IslandCommands.drainRoutedBatchUntil(deadline);
            LockSupport.parkNanos(20_000L);
        }
        long waited = System.nanoTime() - start;
        CLOSED_TURN_WAIT_NANOS.add(waited);
        CLOSED_TURN_WAIT_MAX_NANOS.accumulateAndGet(waited, Math::max);
    }

    private static boolean closedTurnPending(List<IslandRegistry.PIsland> islands, long t) {
        for (IslandRegistry.PIsland island : islands) {
            if (!island.retired && island.logicalTick < t) return true;
        }
        return false;
    }

    /**
     * Physical Main, wrapping {@code isConnected} in {@code ServerConnectionListener.tick} ({@code loop=true})
     * and {@code Connection.tick} ({@code loop=false}): keeps a closed channel alive for this tick when its
     * island listener tick already ran on an open channel, matching vanilla's post-loop close semantics.
     */
    public static boolean connectedForConnectionTick(Connection connection, boolean connected, boolean loop) {
        if (!CLOSED_LISTENER_SKIP || connected && !loop) return connected;
        if (!(connection.getPacketListener() instanceof ServerGamePacketListenerImpl game)) return connected;
        PlayerState state = ((AsyncIslandListenerAccess) game).fabrolia$asyncIslandPlayerState();
        if (state == null) return connected;
        MinecraftServer server = listenerConnectionAccess(game).fabrolia$getServer();
        if (server == null || !RegionalPlayerEntityTicksV2.isPhysicalServerThread(server)) return connected;
        synchronized (state) {
            ServerPlayer player = game.player;
            int tick = server.getTickCount();
            // Revalidate positive check under the monitor so the receipt cannot straddle an island skip.
            if (connected && connection.isConnected()) {
                long l = MainClock.tick();
                boolean anchored = OrderIds.islandsOnMainClock();
                if (state.listenerTurnPlayer != player
                        || (anchored ? state.listenerTurnL != l : state.listenerTurnTick != tick)) {
                    if (state.loopOpenPlayer != player || state.loopOpenListener != game) {
                        state.earlierLoopOpens.clear();
                    } else if (anchored && state.loopOpenL != NO_UNIT_TICK && state.loopOpenL != l) {
                        // A completed packet-only turn has no E permit yet and can outlive the recent history.
                        state.earlierLoopOpens.add(state.loopOpenL);
                        if (headTurnOf(state, player, game, state.loopOpenL)) state.headOpenedAtMainLoop = true;
                        // An existing exact permit retains its receipt even if Main advances beyond the ledger.
                        PendingLate pending = state.pendingRealLate;
                        var early = pending == null ? state.session.unpublishedEarlyPermit() : pending.permit;
                        if (early != null && early.owner().playerIdentity() == player
                                && early.owner().listenerIdentity() == game
                                && early.owner().domainIdentity() instanceof EpochDomain domain
                                && (pending == null ? domain.unitGameTime : pending.unitL) == state.loopOpenL) {
                            early.openedAtMainLoop = true;
                        }
                    }
                    state.loopOpenTick = tick;
                    state.loopOpenL = l;
                    state.loopOpenPlayer = player;
                    state.loopOpenListener = game;
                }
                return true;
            }
            if (player == null || player.hasDisconnected()) return false;
            if (state.mainDisconnectPending || state.connectedThroughPlayer != player
                    || state.connectedThroughTick != tick) {
                if (loop) countLoopDrop(state, state.listenerTurnTick == tick);
                return false;
            }
        }
        if (loop) CLOSED_LISTENER_DEFERRALS.increment();
        return true;
    }

    /** Classifies a closed connection dropped by Main's loop (diagnostics). */
    private static void countLoopDrop(PlayerState state, boolean turnThisTick) {
        IslandRegistry.PIsland island = state.listedIsland;
        long t = MainClock.tick();
        if (island == null) {
            CLOSED_LOOP_DROPS_NO_ISLAND.increment();
        } else if (turnThisTick) {
            CLOSED_LOOP_DROPS_TURN_DONE.increment();
        } else if (t != Long.MIN_VALUE && island.logicalTick >= t) {
            CLOSED_LOOP_DROPS_UNIT_DONE.increment();
        } else {
            CLOSED_LOOP_DROPS_UNIT_OPEN.increment();
        }
    }

    /** Fail-stops a rejected late permit after EARLY_DONE: selects W first, then contains the permit. */
    private static RuntimeException failPendingLateBeforeListener(
            PendingLate pending, String message, String containmentMessage) {
        Throwable failure = publishFatalFailure(new IllegalStateException(message));
        try {
            pending.state.eligible = false;
        } catch (Throwable cleanup) {
            failure = publishFatalFailure(FailStops.mergeFailure(failure, cleanup));
        }
        try {
            IslandPlayerTurnSession.AfterBodyResult contained =
                    pending.state.session.containIslandFailure(pending.permit);
            if (contained != IslandPlayerTurnSession.AfterBodyResult.CONTAINED_NO_MAIN_FALLBACK) {
                throw new IllegalStateException(containmentMessage);
            }
        } catch (Throwable cleanup) {
            failure = publishFatalFailure(FailStops.mergeFailure(failure, cleanup));
        }
        return AsyncIslandPlayerTicks.<RuntimeException>rethrowAs(publishFatalFailure(failure));
    }

    /** Terminalizes a Carpet turn and its optional Main handoff receipt in one success cut. */
    private static void completeCarpetCombinedSuccess(
            PlayerState state, ServerPlayer player, IslandPlayerTurnSession.EarlyPermit<InboundPacket> permit) {
        TurnHandoffReceipt receipt = null;
        Throwable failure = null;
        synchronized (state) {
            try {
                if (terminalHandoffRequiredLocked(state, player, false)) {
                    receipt = prepareTurnHandoffLocked(state, player);
                }
                TurnHandoffReceipt accepted = receipt;
                RegionScheduler.commitSuccessIfHealthy(() -> {
                    if (!state.session.completeCarpetCombined(permit)) {
                        throw new IllegalStateException("Carpet combined A5 turn did not terminalize");
                    }
                    CARPET_COMBINED.increment();
                    if (accepted != null) accepted.acceptPublication();
                });
            } catch (Throwable completionFailure) {
                failure = publishFatalFailure(completionFailure);
                if (receipt != null) failure = receipt.cancelPublication(failure);
            }
        }
        if (failure != null) {
            throw AsyncIslandPlayerTicks.<RuntimeException>rethrowAs(publishFatalFailure(failure));
        }
        if (receipt != null) receipt.runInlineIfNeeded();
    }

    /** Terminalizes a real late half; post-physics handoffs enter MAIN_HANDOFF atomically in the same cut. */
    private static void completeRealLateSuccess(PendingLate pending, boolean postPhysicsHandoff) {
        TurnHandoffReceipt receipt = null;
        DeferredPhysicalDisconnect disconnect = null;
        Throwable failure = null;
        synchronized (pending.state) {
            try {
                boolean handoffRequired = terminalHandoffRequiredLocked(
                        pending.state, pending.player, postPhysicsHandoff);
                if (handoffRequired && postPhysicsHandoff) {
                    closeRealLateIntoMainHandoffLocked(pending);
                } else {
                    if (handoffRequired) {
                        receipt = prepareTurnHandoffLocked(pending.state, pending.player);
                    }
                    TurnHandoffReceipt accepted = receipt;
                    RegionScheduler.commitSuccessIfHealthy(() -> {
                        if (pending.state.pendingRealLate != pending
                                || !pending.state.session.completeRealLate(pending.permit)) {
                            throw new IllegalStateException("A5 real-player late half did not terminalize");
                        }
                        recordRealLateTerminalLocked(pending, postPhysicsHandoff);
                        if (accepted != null) {
                            recordHandoffSourceLocked(pending);
                            accepted.acceptPublication();
                        }
                    });
                }
                if (pending.mainListenerMarker == null) disconnect = pending.state.deferredPhysicalDisconnect;
            } catch (Throwable completionFailure) {
                failure = publishFatalFailure(completionFailure);
                if (receipt != null) failure = receipt.cancelPublication(failure);
            }
        }
        if (failure != null) {
            throw AsyncIslandPlayerTicks.<RuntimeException>rethrowAs(publishFatalFailure(failure));
        }
        if (receipt != null) receipt.runInlineIfNeeded();
        if (disconnect != null) disconnect.publish();
    }

    static final LongAdder LATE_CLOSE_HANDOFFS = new LongAdder();

    /**
     * Caller holds state lock with the running late permit. Atomically CASes LATE_RUNNING -> MAIN_HANDOFF
     * and publishes the closer so a topology rebuild waiting on this close never observes an invalidated
     * ISLAND_READY session without its in-flight handoff.
     */
    private static void closeRealLateIntoMainHandoffLocked(PendingLate pending) {
        PlayerState state = pending.state;
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException("A5 late-close handoff without PlayerState lock");
        }
        if (state.pendingRealLate != pending) {
            throw new IllegalStateException("A5 real-player late half did not terminalize");
        }
        IslandPlayerTurnSession.MainHandoff<InboundPacket> handoff =
                state.session.prepareRealLateMainHandoff(pending.permit).orElseThrow(() ->
                        new IllegalStateException("A5 real-player late half did not terminalize"));
        publishPreparedMainHandoffLocked(state, pending.player, handoff, false, () -> {
            recordRealLateTerminalLocked(pending, true);
            recordHandoffSourceLocked(pending);
        });
        LATE_CLOSE_HANDOFFS.increment();
        MainFallbackStats.HANDOFFS.increment("post-physics topology loss");
        if (pending.mainListenerMarker != null && OrderIds.islandsOnMainClock()) {
            // Land via the queued-listener path since E already ran.
            state.handoffQueuedL = Math.max(state.handoffQueuedL, pending.unitL);
        }
    }

    /** Fixed terminal writes of a real late close; part of its success cut. */
    private static void recordRealLateTerminalLocked(PendingLate pending, boolean postPhysicsHandoff) {
        if (pending.mainListenerMarker == null) pending.state.pendingRealLate = null;
        REAL_LATE.increment();
        if (postPhysicsHandoff) {
            pending.state.eligible = false;
            pending.state.lifecycleInvalidated = true;
            POST_PHYSICS_HANDOFFS.increment();
        }
    }

    private static void recordHandoffSourceLocked(PendingLate pending) {
        if (pending.mainL != Long.MIN_VALUE) {
            pending.state.handoffSourceL = pending.unitL;
            pending.state.handoffSourceMainL = pending.mainL;
        }
    }

    /** Caller holds state. */
    private static boolean terminalHandoffRequiredLocked(
            PlayerState state, ServerPlayer player, boolean forcedPostPhysics) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException("A5 terminal handoff decision without PlayerState lock");
        }
        IslandPlayerTurnSession.View view = state.session.view();
        IslandPlayerTurnSession.OwnerStamp owner = view.owner();
        if (owner == null || owner.playerIdentity() != player || owner.listenerIdentity() != player.connection) {
            throw new IllegalStateException("A5 terminal handoff lost its exact player/listener owner");
        }
        if (state.mainDisconnectPending) {
            return state.deferredPhysicalDisconnect != null && state.pendingRealLate != null
                    && state.pendingRealLate.mainListenerMarker != null;
        }
        if (!forcedPostPhysics && netherOwnsQuarantinedSuffixLocked(state, player)) return false;
        return forcedPostPhysics || !state.mainIngress.isEmpty() || state.lifecycleInvalidated;
    }

    /** Offers the current-tick task before entering the scheduler success cut. */
    private static TurnHandoffReceipt prepareTurnHandoffLocked(PlayerState state, ServerPlayer player) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException("A5 terminal handoff offer without PlayerState lock");
        }
        MinecraftServer server = player.level().getServer();
        if (server == null) {
            throw new IllegalStateException("A5 terminal handoff lost its server");
        }
        TurnHandoffReceipt receipt = new TurnHandoffReceipt(server, state, player);
        receipt.preparePublication();
        return receipt;
    }

    /** Immutable identity proof for the retained PendingLate head (excludes mutable lifecycle state). */
    static boolean pendingRealPlayerBeforeLateInvariantLocked(PendingLate pending, IslandRegistry.PIsland island) {
        if (pending == null || island == null || !Thread.holdsLock(pending.state)
                || pending.player == null || pending.listener == null
                || pending.owner == null || pending.permit == null
                || pending.state.listenerGate != pending.listener
                || !pending.matchesSourceOwnerLocked(island)
                || !pending.state.session.isAwaitingRealLate(pending.permit)) {
            return false;
        }
        return pending.listener instanceof AsyncIslandListenerAccess listenerAccess
                && listenerAccess.fabrolia$asyncIslandPlayerState() == pending.state;
    }

    /** Death keeps player/listener/level identity while unloading the client; its late listener slot is still owed. */
    private static boolean pendingDeathLateAuthorityLocked(PendingLate pending, IslandRegistry.PIsland island) {
        if (!Thread.holdsLock(pending.state)) {
            throw new IllegalStateException("A5 death-late proof without state lock");
        }
        ServerPlayer player = pending.player;
        long lifecycle = ((PlayerTickPhaseStamp) player).fabrolia$playerLifecycleEpoch();
        return pending.state.hardLifecycleExitPending
                && !pending.state.mainDisconnectPending
                && pending.state.deathLateLifecycleEpoch == lifecycle
                && lifecycleEpochMatchesPendingAuthority(lifecycle, pending.owner.lifecycleEpoch(), true)
                && player.isDeadOrDying()
                && !player.isRemoved()
                && player.getRemovalReason() == null
                && !player.isChangingDimension()
                && !player.hasDisconnected()
                && player.connection == pending.listener
                && pending.listener.player == player
                && player.level() == island.domainLevel();
    }

    /**
     * True when a soft cut between halves keeps the owed listener tick on the source island before post-physics
     * handoff.
     */
    static boolean softLateAuthority(boolean immutableLateAuthority, boolean lifecycleCut,
                                     boolean hardLifecycleCut, boolean softLive,
                                     boolean onSourceIsland, boolean removed) {
        return immutableLateAuthority && lifecycleCut && !hardLifecycleCut
                && softLive && onSourceIsland && !removed;
    }

    private static boolean onSourceIslandForLate(ServerPlayer player, IslandRegistry.PIsland island) {
        if (!(player.level() instanceof ServerLevel level) || level != island.domainLevel()) {
            return false;
        }
        RegionizedServer rs = RegionScheduler.forLevel(level);
        return rs != null && rs.islandOwnerOfChunk(player.chunkPosition().pack()) == island;
    }

    /** Formats diagnostic legs of a refused soft late cut. */
    private static String softLateCutLegsLocked(PendingLate pending, IslandRegistry.PIsland island,
                                                boolean immutableLateAuthority,
                                                boolean softLive, boolean onSourceIsland) {
        PlayerState state = pending.state;
        ServerPlayer player = pending.player;
        long lifecycle = ((PlayerTickPhaseStamp) player).fabrolia$playerLifecycleEpoch();
        return "player=" + player.getScoreboardName()
                + " phase=" + state.session.view().phase()
                + " invalidated=" + state.lifecycleInvalidated
                + " audited=" + state.auditedLifecycleMutationPending
                + " eligible=" + state.eligible
                + " lifecycleEpoch=" + lifecycle + "/" + pending.owner.lifecycleEpoch()
                + " immutable=" + immutableLateAuthority
                + " live=" + softLive
                + " onSourceIsland=" + onSourceIsland
                + " removed=" + player.isRemoved()
                + " island=" + island.id;
    }

    /** Same-source death proof, bypassing only {@code hasClientLoaded()}. */
    private static boolean stillCurrentForDeathLate(
            IslandPlayerTurnSession.OwnerStamp owner, ServerPlayer player,
            ServerGamePacketListenerImpl listener, RegionizedServer rs,
            IslandRegistry.PIsland island, EpochDomain domain, long deathLateLifecycleEpoch) {
        long lifecycle = ((PlayerTickPhaseStamp) player).fabrolia$playerLifecycleEpoch();
        return rs != null
                && enabledForAsync(rs)
                && rs.level == player.level()
                && !island.retired
                && island.domain == domain
                && ownerFieldsMatch(owner, player, listener, island, domain,
                owner.lifecycleEpoch(), IslandPlayerTurnSession.PlayerKind.REAL)
                && lifecycleEpochMatchesPendingAuthority(lifecycle, owner.lifecycleEpoch(), true)
                && lifecycle == deathLateLifecycleEpoch
                && player.isDeadOrDying()
                && !player.isRemoved()
                && player.getRemovalReason() == null
                && !player.isChangingDimension()
                && !player.hasDisconnected()
                && player.connection == listener
                && listener.player == player;
    }

    /**
     * Polls and sends block updates and block entity updates journaled by this exact owner before
     * leaving the packet turn, so neither a later handoff nor {@code listener.tick()} can emit the
     * prediction ACK first.
     */
    static void sendPredictedBlockCorrections(PlayerState state, ServerPlayer player,
                                              ServerGamePacketListenerImpl listener,
                                              IslandPlayerTurnSession.OwnerStamp owner) {
        Set<Long> sent = null;
        PredictedBlockChange correction;
        while ((correction = state.predictedBlockChanges.poll()) != null) {
            if (!correction.owner.matchesExactly(owner)) continue;
            if (listener.player != player || player.connection != listener
                    || player.level() != ((IslandRegistry.PIsland) owner.islandIdentity()).level) {
                continue;
            }
            if (sent == null) sent = new HashSet<>();
            if (!sent.add(correction.position)) continue;
            BlockPos pos = BlockPos.of(correction.position);
            ServerLevel level = player.level();
            BlockState blockState = level.getBlockState(pos);
            listener.send(new ClientboundBlockUpdatePacket(pos, blockState));
            if (blockState.hasBlockEntity()) {
                // Match ChunkHolder.broadcastChanges so block entity packets and loader attachments precede ACK.
                ServerChunkCache chunks = level.getChunkSource();
                ChunkHolder holder = chunks == null ? null : chunks.getVisibleChunkIfPresent(ChunkPos.pack(pos));
                if (holder instanceof MainPacketBlockCorrections.Holder broadcast) {
                    broadcast.fabrolia$broadcastBlockEntity(List.of(player), level, pos);
                }
            }
        }
    }

    /** Called from ServerPlayer.tick's wrapper to authenticate the active early turn. */
    public static void markServerPlayerTickEntered(ServerPlayer player) {
        TurnContext context = TURN.get();
        if (context == null) {
            noteMainEntityBody(player);
            return;
        }
        if (context.player != player || context.late) {
            throw new IllegalStateException("ServerPlayer.tick entered outside its A5 early owner");
        }
        if (context.serverPlayerTickEntered) {
            throw new IllegalStateException("ServerPlayer.tick entered twice in one A5 turn");
        }
        context.serverPlayerTickEntered = true;
    }

    /**
     * Records a Main entity body run outside an ingress ordinal (e.g. via vehicle or global pass),
     * claiming any listener tick left to the island for that tick behind this body on Main.
     */
    public static void noteMainEntityBody(ServerPlayer player) {
        if (!(player instanceof AsyncIslandPlayerAccess) || !enabledForAsync()
                || physicalMain(player) != MinecraftThreadCheck.YES) return;
        PlayerState state = state(player);
        if (state == null) return;
        long routed = IslandClock.routedOwnerTick();
        synchronized (state) {
            if (state.activeMainEntityFallback != null && state.mainEntityFallbackAdmitted) return;
            long l = routed != -1L ? routed : unitOrMainTick();
            state.mainBodies.add(l);
            // A cut turn's Main body brings its own listener tick.
            if (state.cutTurn != null && state.cutTurn.l() == l) return;
            IslandPlayerTurnSession.Phase phase = state.session.view().phase();
            ServerGamePacketListenerImpl listener = player.connection;
            if (state.mainDisconnectPending || state.listenerGate != null && state.listenerGate != listener
                    || phase != IslandPlayerTurnSession.Phase.MAIN && !isMainHandoffPhase(phase)
                    || !keepsUpWithMain(l) || !takeIslandListenerLocked(state, listener, l)) return;
            enqueueMainIngressLocked(state, listener, InboundPacket.listenerTick(listener, state.islandListenerBody));
            state.mainListeners.add(l);
        }
    }

    public static boolean isIslandPlayerTickOf(Entity entity) {
        TurnContext context = TURN.get();
        return context != null && context.player == entity;
    }

    public static boolean inOwnerTurn() {
        return TURN.get() != null;
    }

    public static boolean inPacketReplay() {
        TurnContext replay = PACKET_REPLAY.get();
        return replay != null && replay == TURN.get();
    }

    public static boolean inPacketReplay(ServerPlayer player) {
        TurnContext replay = PACKET_REPLAY.get();
        return replay != null && replay.player == player && replay == TURN.get();
    }

    /** Supported player types whose vanilla callbacks may run on an island. */
    public static boolean supportsIslandPlayerType(ServerPlayer player) {
        return player != null && classifyPlayer(player) != null;
    }

    /** True if {@code chunkPos} belongs to the island currently executing {@code player}'s packet replay. */
    public static boolean ownsPacketInteractionTarget(ServerPlayer player, long chunkPos) {
        if (!inPacketReplay(player)) return false;
        TurnContext turn = TURN.get();
        RegionizedServer runtime = RegionScheduler.forLevel(player.level());
        if (turn == null || runtime == null || !runtime.asyncActive || turn.island.retired) return false;
        return runtime.islandOwnerOfChunk(chunkPos) == turn.island;
    }

    /**
     * Returns row-major loaded chunks for the inclusive rectangle when {@code player}'s active island
     * turn exclusively owns every chunk in it; null otherwise (caller falls back to fenced Main).
     */
    public static LevelChunk[] turnOwnedLoadedChunks(
            ServerPlayer player, ServerLevel level,
            int minChunkX, int minChunkZ, int maxChunkX, int maxChunkZ) {
        TurnContext turn = TURN.get();
        if (turn == null || turn.player != player || player.level() != level) return null;
        RegionizedServer runtime = RegionScheduler.forLevel(level);
        if (runtime == null || runtime.level != level || !runtime.asyncActive || turn.island.retired) return null;
        int width = maxChunkX - minChunkX + 1;
        int height = maxChunkZ - minChunkZ + 1;
        if (width <= 0 || height <= 0) return new LevelChunk[0];
        var source = level.getChunkSource();
        var chunks = new LevelChunk[width * height];
        for (int chunkZ = minChunkZ, i = 0; chunkZ <= maxChunkZ; chunkZ++) {
            for (int chunkX = minChunkX; chunkX <= maxChunkX; chunkX++, i++) {
                if (runtime.islandOwnerOfChunk(ChunkPos.pack(chunkX, chunkZ)) != turn.island
                        || (chunks[i] = source.getChunkNow(chunkX, chunkZ)) == null) {
                    return null;
                }
            }
        }
        return chunks;
    }

    /**
     * Journals a block changed during island packet replay so the actor receives an authoritative update before its
     * prediction ACK.
     */
    public static void recordPredictedBlockChange(BlockPos pos) {
        if (pos == null) return;
        TurnContext replay = PACKET_REPLAY.get();
        if (replay == null || replay != TURN.get()
                || replay.owner.listenerIdentity() != replay.player.connection
                || replay.owner.kind() != IslandPlayerTurnSession.PlayerKind.REAL) {
            return;
        }
        replay.state.predictedBlockChanges.add(new PredictedBlockChange(pos.asLong(), replay.owner));
    }

    /** Network-thread MPSC publication; never blocks on the island or Main. */
    public static boolean enqueuePacket(Packet<?> packet, PacketListener listener) {
        if (!(listener instanceof ServerGamePacketListenerImpl game) || packet == null) {
            return false;
        }
        PlayerState state = ((AsyncIslandListenerAccess) game).fabrolia$asyncIslandPlayerState();
        if (state == null) state = bindListenerState(game);
        if (state == null) return false;
        synchronized (state) {
            if (state.listenerGate != null && state.listenerGate != game) {
                throw new IllegalStateException("A5 listener gate changed identity");
            }
            state.listenerGate = game;
            IslandPlayerTurnSession.View view = state.session.view();
            IslandPlayerTurnSession.OwnerStamp owner = view.owner();
            ServerPlayer currentPlayer = game.player;

            if (view.phase() == IslandPlayerTurnSession.Phase.DISCONNECTED || state.mainDisconnectPending) {
                // Terminalized gate absorbs stale packets so they neither hit vanilla Main nor open a handoff.
                return true;
            }

            // Once older obligations drain, OFF venues and unsupported player subclasses resume vanilla PacketUtils.
            if ((!enabledForAsync() || currentPlayer == null || classifyPlayer(currentPlayer) == null)
                    && view.phase() == IslandPlayerTurnSession.Phase.MAIN
                    && !hasOwnerAdmissionCutLocked(state)) {
                return false;
            }
            InboundPacket inbound = new InboundPacket(packet, listener);
            AsyncIslandPacketPolicy.Lane policy = hasInvalidBlockAckSequence(packet)
                    ? AsyncIslandPacketPolicy.Lane.MAIN_FIFO : AsyncIslandPacketPolicy.classify(packet);

            // Old island FIFO closes once respawn replaces listener.player; successor packets go to Main ingress.
            boolean exactIslandOwner = owner != null
                    && owner.listenerIdentity() == listener && owner.playerIdentity() == currentPlayer;
            boolean handingOff = state.lifecycleInvalidated || isMainHandoffPhase(view.phase());
            boolean mayUseIslandFifo = !state.mainIngressScheduled
                    && state.mainIngress.isEmpty()
                    && !state.mainDisconnectPending
                    && policy == AsyncIslandPacketPolicy.Lane.ISLAND_FIFO
                    && exactIslandOwner
                    && (handingOff || state.eligible && enabledForAsync());
            if (mayUseIslandFifo && state.session.enqueuePacket(owner, inbound).isPresent()) {
                PACKETS_QUEUED.increment();
                return true;
            }

            if (policy == AsyncIslandPacketPolicy.Lane.MAIN_FIFO && owner != null
                    && !handingOff && view.phase() != IslandPlayerTurnSession.Phase.MAIN
                    && !state.mainIngressScheduled && state.mainIngress.isEmpty()) {
                if (hasInvalidBlockAckSequence(packet)) {
                    MainFallbackStats.invalidAckPacket(packet);
                } else {
                    MainFallbackStats.mainLanePacket(packet);
                }
            }
            enqueueMainIngressLocked(state, game, inbound);
            if (view.phase() == IslandPlayerTurnSession.Phase.ISLAND_READY
                    && owner != null
                    && owner.playerIdentity() instanceof ServerPlayer oldPlayer
                    && !netherOwnsQuarantinedSuffixLocked(state, oldPlayer)) {
                scheduleMainHandoffLocked(state, oldPlayer, false);
            }
            PACKETS_QUEUED.increment();
            return true;
        }
    }

    /**
     * {@link #enqueuePacket} for stage two of a chat message/command ({@code tryHandleChat}): when
     * invoked from inside this listener's active Main ingress handler without a Nether reservation,
     * prepends to the FIFO head so later packets (e.g. respawn) cannot overtake stage two.
     */
    public static boolean enqueueChatStageTwo(Packet<?> packet, PacketListener listener) {
        if (packet != null && listener instanceof ServerGamePacketListenerImpl game
                && game.player != null && physicalMain(game.player) == MinecraftThreadCheck.YES) {
            PlayerState state = ((AsyncIslandListenerAccess) game).fabrolia$asyncIslandPlayerState();
            if (state != null) {
                synchronized (state) {
                    if (state.mainIngressHandlerActive && state.mainIngressScheduled
                            && state.listenerGate == game && !state.mainDisconnectPending
                            && state.netherReservation == null
                            && state.session.view().phase() == IslandPlayerTurnSession.Phase.MAIN) {
                        state.mainIngress.addFirst(new InboundPacket(packet, listener));
                        PACKETS_QUEUED.increment();
                        CHAT_STAGE_TWO_AT_HEAD.increment();
                        return true;
                    }
                }
            }
        }
        return enqueuePacket(packet, listener);
    }

    /** Pure decoded-input validation: only the four destroy-family actions consume a PlayerAction sequence. */
    private static boolean hasInvalidBlockAckSequence(Packet<?> packet) {
        if (packet == null) return false;
        Class<?> type = packet.getClass();
        if (type == ServerboundUseItemPacket.class) {
            return ((ServerboundUseItemPacket) packet).sequence() < 0;
        }
        if (type == ServerboundUseItemOnPacket.class) {
            return ((ServerboundUseItemOnPacket) packet).sequence() < 0;
        }
        if (type == ServerboundPlayerActionPacket.class) {
            ServerboundPlayerActionPacket action = (ServerboundPlayerActionPacket) packet;
            return switch (action.getAction()) {
                case START_DESTROY_BLOCK, CHANGE_DESTROY_DIRECTION, ABORT_DESTROY_BLOCK,
                     STOP_DESTROY_BLOCK -> action.getSequence() < 0;
                default -> false;
            };
        }
        return false;
    }

    /** Starts an ordered packet-policy or lifecycle handoff after body terminalization. */
    private static void schedulePendingMainIngressHandoff(PlayerState state, ServerPlayer player) {
        synchronized (state) {
            if (state.mainDisconnectPending) return;
            if (state.mainIngress.isEmpty() && !state.lifecycleInvalidated) return;
            if (netherOwnsQuarantinedSuffixLocked(state, player)) return;
            IslandPlayerTurnSession.View view = state.session.view();
            if (view.phase() != IslandPlayerTurnSession.Phase.ISLAND_READY) return;
            IslandPlayerTurnSession.OwnerStamp owner = view.owner();
            if (owner == null || owner.playerIdentity() != player) {
                throw new IllegalStateException(
                        "A5 Main ingress boundary terminalized under another player owner");
            }
            scheduleMainHandoffLocked(state, player, false);
        }
    }

    /** Physical-Main ownership edge for the play-listener tick; serialized against {@link #ensureOwner}. */
    public static void runMainListenerTick(ServerGamePacketListenerImpl listener, Runnable tick) {
        Objects.requireNonNull(tick, "tick");
        // Queued ticks run outside vanilla's connection loop; direct ticks run inside it.
        Runnable body = () -> runUnderConnectionLoop(listener, tick);
        VanillaOutcome<Void> outcome = new VanillaOutcome<>();
        MainExecutionLease lease = beginMainListenerTick(listener, body);
        if (!lease.runOriginal || listener == null || listener.player == null
                || physicalMain(listener.player) != MinecraftThreadCheck.YES) {
            lease.execute(() -> outcome.run(tick));
            outcome.get();
            return;
        }
        lease.execute(() -> {
            ServerPlayer player = listener.player;
            long lifecycle = player instanceof PlayerTickPhaseStamp stamp
                    ? stamp.fabrolia$playerLifecycleEpoch() : 0L;
            RegionScheduler.runListenerTickWithMainClaim(player, () -> {
                if (cancelDirectMainListenerTick(lease.state, listener, player, lifecycle, body)) return;
                if (lease.state != null) {
                    synchronized (lease.state) {
                        lease.state.mainListeners.add(MainClock.tick());
                    }
                }
                IslandFunctionHead.runRemovedPlayerPass(player);
                outcome.run(tick);
                if (listener.player == player && (player.isPassenger() || player.isVehicle())) {
                    RideConnectionWindow.afterListener(player);
                }
            }, () -> cancelDirectMainListenerTick(lease.state, listener, player, lifecycle, body));
        });
        outcome.get();
    }

    /**
     * Cancels a direct Main listener tick if a claim wait pumped a lifecycle change, disconnect, or
     * Nether transfer (in the Nether case, queues the listener tick behind the transfer marker).
     */
    private static boolean cancelDirectMainListenerTick(
            PlayerState state, ServerGamePacketListenerImpl listener,
            ServerPlayer player, long lifecycle, Runnable body) {
        if (state == null) {
            return listener.player != player || player.connection != listener
                    || !listener.isAcceptingMessages()
                    || player instanceof PlayerTickPhaseStamp stamp
                    && stamp.fabrolia$playerLifecycleEpoch() != lifecycle;
        }
        synchronized (state) {
            if (isExactCleanTerminalDisconnectLocked(state, player, listener)) return true;
            if (state.listenerGate != listener
                    || ((AsyncIslandListenerAccess) listener).fabrolia$asyncIslandPlayerState() != state
                    || state.mainExecutionLeases <= 0) {
                throw new IllegalStateException("A5 direct listener lost its Main lease");
            }
            ServerPlayer current = listener.player;
            if (current == null || current.connection != listener) {
                throw new IllegalStateException("A5 direct listener lost its current player");
            }
            if (current != player
                    || player instanceof PlayerTickPhaseStamp stamp
                    && stamp.fabrolia$playerLifecycleEpoch() != lifecycle) {
                return true;
            }
            if (state.session.view().phase() != IslandPlayerTurnSession.Phase.MAIN
                    || state.mainDisconnectPending) {
                throw new IllegalStateException("A5 direct listener changed ownership during claim");
            }
            NetherPortalPlayerAccess.PlayerReservation nether = state.netherReservation;
            if (nether != null && nether.player == player && nether.listener == listener) {
                enqueueMainIngressLocked(state, listener, InboundPacket.listenerTick(listener, body));
                state.mainListeners.add(MainClock.tick());
                DIRECT_LISTENER_NETHER_QUEUED.increment();
                if (ClockTrace.ENABLED) ClockTrace.listener(player, "netherQueuedInClaim", "MAIN");
                return true;
            }
            return false;
        }
    }

    private static MainExecutionLease beginMainListenerTick(ServerGamePacketListenerImpl listener, Runnable body) {
        if (listener == null) {
            return new MainExecutionLease(null, true);
        }
        ServerPlayer player = listener.player;
        if (player == null || physicalMain(player) != MinecraftThreadCheck.YES) {
            return new MainExecutionLease(null, true);
        }
        PlayerState state = ((AsyncIslandListenerAccess) listener).fabrolia$asyncIslandPlayerState();
        if (state == null) {
            if (!RegionScheduler.isActive() || !(player instanceof AsyncIslandPlayerAccess)) {
                return new MainExecutionLease(null, true);
            }
            // Bind even when player simulation is OFF so a portal captured inside the body sees this lease.
            state = bindListenerIdentity(listener);
        }
        if (state == null) throw new IllegalStateException("A5 could not publish the Main listener gate");
        synchronized (state) {
            if (state.listenerGate != null && state.listenerGate != listener) {
                throw new IllegalStateException("A5 Main listener crossed its gate identity");
            }
            state.listenerGate = listener;
            IslandPlayerTurnSession.Phase phase = state.session.view().phase();
            if (phase == IslandPlayerTurnSession.Phase.DISCONNECTED
                    || state.mainDisconnectPending
                    || isIslandListenerOwnedPhase(phase)
                    && !(phase == IslandPlayerTurnSession.Phase.ISLAND_READY
                    && state.netherReservation != null
                    && netherSourceReadyLocked(state.netherReservation))) {
                if (isMainHandoffPhase(phase) && !state.mainDisconnectPending
                        && state.owedHandoffListenerL != Long.MIN_VALUE
                        && state.owedHandoffListenerL == MainClock.tick()) {
                    state.owedHandoffListenerL = Long.MIN_VALUE;
                    enqueueMainIngressLocked(state, listener, InboundPacket.listenerTick(listener, body));
                    HANDOFF_OWED_LISTENERS.increment();
                    if (ClockTrace.ENABLED) ClockTrace.listener(player, "owedQueued", String.valueOf(phase));
                } else if (isMainHandoffPhase(phase) && !state.mainDisconnectPending
                        && state.lastIslandTurnL != MainClock.tick()) {
                    HANDOFF_LISTENER_SKIPS.increment();
                    if (state.owedHandoffListenerL != Long.MIN_VALUE) HANDOFF_LISTENER_STALE.increment();
                    long t = MainClock.tick();
                    if (t != Long.MIN_VALUE && OrderIds.islandsOnMainClock()
                            && state.owedMainEntityOrdinals > 0 && state.lastEntityOrdinalL == t) {
                        enqueueMainIngressLocked(state, listener, InboundPacket.listenerTick(listener, body));
                        state.handoffQueuedL = t;
                        HANDOFF_SKIP_QUEUED.increment();
                        if (ClockTrace.ENABLED) {
                            ClockTrace.listener(player, "handoffQueued lastTurnL=" + state.lastIslandTurnL,
                                    String.valueOf(phase));
                        }
                    } else {
                        noteConnSkipLocked(state, listener, body, phase);
                        if (ClockTrace.ENABLED) {
                            ClockTrace.listener(player, "handoffSkip owedL=" + state.owedHandoffListenerL
                                    + " lastTurnL=" + state.lastIslandTurnL, String.valueOf(phase));
                        }
                    }
                } else if (!state.mainDisconnectPending && state.lifecycleInvalidated
                        && state.pendingRealLate != null && OrderIds.islandsOnMainClock()
                        && state.pendingRealLate.unitL != MainClock.tick()) {
                    // Retained late slot is for another tick; destination's fallback E needs this listener.
                    long t = MainClock.tick();
                    if (state.owedMainEntityOrdinals > 0 && state.lastEntityOrdinalL == t) {
                        enqueueMainIngressLocked(state, listener, InboundPacket.listenerTick(listener, body));
                        state.handoffQueuedL = t;
                    } else {
                        noteConnSkipLocked(state, listener, body, phase);
                    }
                } else {
                    if (phase != IslandPlayerTurnSession.Phase.DISCONNECTED && !isMainHandoffPhase(phase)
                            && !state.mainDisconnectPending) {
                        noteIslandListenerLocked(state, listener, body);
                    }
                    if (ClockTrace.ENABLED) ClockTrace.listener(player, "islandOwned", String.valueOf(phase));
                }
                return new MainExecutionLease(state, false);
            }
            if (state.netherReservation != null) {
                if (state.lastIslandListenerPlayer != player
                        || state.lastIslandListenerServerTick != player.level().getServer().getTickCount()) {
                    enqueueMainIngressLocked(state, listener, InboundPacket.listenerTick(listener, body));
                    state.mainListeners.add(MainClock.tick());
                    if (ClockTrace.ENABLED) ClockTrace.listener(player, "netherQueued", String.valueOf(phase));
                }
                return new MainExecutionLease(state, false);
            }
            MinecraftServer server = player.level().getServer();
            if (server != null && state.lastIslandListenerPlayer == player
                    && state.lastIslandListenerServerTick == server.getTickCount()
                    && (!OrderIds.islandsOnMainClock() || state.lastIslandTurnL == MainClock.tick())) {
                // Suppress duplicate listener tick when island late slot already ran and handed back this tick.
                if (ClockTrace.ENABLED) ClockTrace.listener(player, "dupSameTick", String.valueOf(phase));
                return new MainExecutionLease(state, false);
            }
            if (phase == IslandPlayerTurnSession.Phase.MAIN
                    && !state.mainIngressScheduled && !state.mainIngress.isEmpty()) {
                // Liveness fallback if A5 toggled OFF or topology vanished before an island ordinal reattached.
                armMainIngressIfRequiredLocked(state, listener);
            }
            if (hasOwnerAdmissionCutLocked(state)) {
                boolean owedListener = state.owedHandoffListenerL != Long.MIN_VALUE
                        && state.owedHandoffListenerL == MainClock.tick();
                if (phase == IslandPlayerTurnSession.Phase.MAIN
                        && (owedListener
                        || (state.mainEntityFallbackPending || !state.mainIngress.isEmpty())
                        && !islandPrefixHeadMayResumeLocked(
                                state, listener, player, state.session.view()))) {
                    enqueueMainIngressLocked(state, listener, InboundPacket.listenerTick(listener, body));
                    state.mainListeners.add(MainClock.tick());
                    if (state.owedHandoffListenerL == MainClock.tick()) {
                        state.owedHandoffListenerL = Long.MIN_VALUE;
                        HANDOFF_OWED_LISTENERS.increment();
                    }
                    MAIN_LISTENER_QUEUED.increment();
                    if (ClockTrace.ENABLED) ClockTrace.listener(player, "cutQueued", String.valueOf(phase));
                } else {
                    boolean queued = cutListenerSkipLocked(state, listener, body, phase);
                    if (ClockTrace.ENABLED) {
                        ClockTrace.listener(player, queued ? "cutMainBody" : "cutSkip", String.valueOf(phase));
                    }
                }
                return new MainExecutionLease(state, false);
            }
            IslandPlayerTurnSession.PlayerKind kind = RegionalPlayerEntityTicksV2.enabled()
                    ? classifyPlayer(player) : null;
            if (kind != null) {
                RegionizedServer runtime = player.level() instanceof ServerLevel level
                        ? RegionScheduler.forLevel(level) : null;
                if (enabledForAsync(runtime)) {
                    long chunk = player.chunkPosition().pack();
                    IslandRegistry.PIsland venue = runtime.islandOwnerOfChunk(chunk);
                    Region venueRegion = runtime.regionizer().peekRegionForChunk(chunk);
                    if (venue != null && !venue.retired && venue.domain != null
                            && venue.domain.owner == venue && venueRegion != null
                            && venueRegion.state() == RegionState.ACTIVE
                            && venueRegion.domain == venue.domain
                            && runtime.regionMatches(venueRegion, player.chunkPosition())
                            && eligible(player, player.level(), kind)
                            && state.owedHandoffListenerL != MainClock.tick()) {
                        // eligible exact player is about to be admitted by its autonomous
                        // island; skip here and record in the skipped-turn ledger.
                        if (!venueListenerSkipLocked(state, listener, body, phase)) {
                            if (ClockTrace.ENABLED) {
                                ClockTrace.listener(player, "venueMainBody", String.valueOf(phase));
                            }
                            return runMainListenerLeaseLocked(state, player, phase);
                        }
                        if (ClockTrace.ENABLED) ClockTrace.listener(player, "venueSkip", String.valueOf(phase));
                        return new MainExecutionLease(state, false);
                    }
                }
            }
            return runMainListenerLeaseLocked(state, player, phase);
        }
    }

    /** State lock: Main runs this connection tick's listener body directly. */
    private static MainExecutionLease runMainListenerLeaseLocked(
            PlayerState state, ServerPlayer player, IslandPlayerTurnSession.Phase phase) {
        state.lastIslandListenerPlayer = null;
        if (state.mainExecutionLeases == Integer.MAX_VALUE) {
            throw new IllegalStateException("A5 Main execution lease count exhausted");
        }
        if (state.owedHandoffListenerL != Long.MIN_VALUE) {
            if (state.owedHandoffListenerL == MainClock.tick()) HANDOFF_OWED_LISTENERS.increment();
            state.owedHandoffListenerL = Long.MIN_VALUE;
        }
        state.mainExecutionLeases++;
        if (ClockTrace.ENABLED) ClockTrace.listener(player, "run", String.valueOf(phase));
        return new MainExecutionLease(state, true);
    }

    /**
     * State lock: venue-skip decision for a Main-phase player about to be admitted by an island.
     * Returns false when Main already ran this tick's entity body (so Main runs the listener now).
     */
    static boolean venueListenerSkipLocked(PlayerState state, ServerGamePacketListenerImpl listener,
                                           Runnable body, IslandPlayerTurnSession.Phase phase) {
        long t = MainClock.tick();
        if (state.lastIslandTurnL == t) return true;
        if (mainHasEntityBodyOfTickLocked(state, t)) {
            VENUE_MAIN_BODY_LISTENERS.increment();
            if (state.owedMainEntityOrdinals == 0 && state.mainIngress.isEmpty()) return false;
            enqueueMainIngressLocked(state, listener, InboundPacket.listenerTick(listener, body));
            return true;
        }
        VENUE_LISTENER_SKIPS.increment();
        noteConnSkipLocked(state, listener, body, phase);
        return true;
    }

    /**
     * State lock: cut-skip decision for a Main-phase player behind an admission cut whose island may
     * resume the prefix. Returns true if queued behind Main's entity body of this tick.
     */
    static boolean cutListenerSkipLocked(PlayerState state, ServerGamePacketListenerImpl listener,
                                         Runnable body, IslandPlayerTurnSession.Phase phase) {
        long t = MainClock.tick();
        if (phase != IslandPlayerTurnSession.Phase.MAIN || state.lastIslandTurnL == t) return false;
        if (!state.mainDisconnectPending && mainHasEntityBodyOfTickLocked(state, t)) {
            enqueueMainIngressLocked(state, listener, InboundPacket.listenerTick(listener, body));
            CUT_MAIN_BODY_LISTENERS.increment();
            return true;
        }
        CUT_LISTENER_SKIPS.increment();
        noteConnSkipLocked(state, listener, body, phase);
        return false;
    }

    /** State lock: true when Main already ran or queued this player's entity body for tick {@code t}. */
    private static boolean mainHasEntityBodyOfTickLocked(PlayerState state, long t) {
        return t != Long.MIN_VALUE && OrderIds.islandsOnMainClock() && state.lastEntityOrdinalL == t;
    }

    private static void replayMainListenerTick(PlayerState state, ServerGamePacketListenerImpl listener, Runnable body) {
        ServerPlayer player;
        MainExecutionLease lease;
        synchronized (state) {
            player = listener.player;
            if (state.listenerGate != listener || player == null || player.connection != listener
                    || physicalMain(player) != MinecraftThreadCheck.YES
                    || state.session.view().phase() != IslandPlayerTurnSession.Phase.MAIN
                    || !state.mainIngressScheduled || !state.mainIngressHandlerActive) {
                throw new IllegalStateException("A5 deferred listener tick lost its Main session");
            }
            if (state.mainExecutionLeases == Integer.MAX_VALUE) {
                throw new IllegalStateException("A5 Main execution lease count exhausted");
            }
            lease = new MainExecutionLease(state, true);
            state.mainExecutionLeases++;
        }
        // Claim the listener's current player (may have been replaced by respawn since enqueue).
        lease.execute(() -> RegionScheduler.runListenerTickWithMainClaim(player, () -> {
            synchronized (state) {
                // Claim waits may pump a routed disconnect; cancel this polled but unentered tick.
                if (isExactCleanTerminalDisconnectLocked(state, player, listener)) return;
                if (state.listenerGate != listener || listener.player != player
                        || player.connection != listener
                        || state.session.view().phase() != IslandPlayerTurnSession.Phase.MAIN
                        || !state.mainIngressScheduled || !state.mainIngressHandlerActive) {
                    throw new IllegalStateException("A5 deferred listener session changed during claim");
                }
            }
            IslandFunctionHead.runRemovedPlayerPass(player);
            body.run();
        }, null));
        // A stop or a command on this player can come before the boundary that ends Main's own departures.
        NetherPortalTransfers.completeTickLocalDeparture(player);
    }

    /** {@code claimed}: entered once by its published task or by stop settling ({@link #settleOwnWorkAtStop}). */
    private record DeferredPhysicalDisconnect(PlayerState state, ServerGamePacketListenerImpl listener,
                                               MinecraftServer server, Runnable body, AtomicBoolean claimed) {
        DeferredPhysicalDisconnect(PlayerState state, ServerGamePacketListenerImpl listener,
                                   MinecraftServer server, Runnable body) {
            this(state, listener, server, body, new AtomicBoolean());
        }

        void publish() {
            RegionScheduler.runSuccessBodyIfHealthy(() -> server.schedule(new TickTask(
                    server.getTickCount(), this::runOnce)));
        }

        void runOnce() {
            if (!claimed.compareAndSet(false, true)) return;
            runFailStopMainTask(() -> runPhysicalMainDisconnect(listener, server, body, this));
        }
    }

    /**
     * Marks a vanilla physical-Main disconnect before its blocking teardown runs so lifecycle
     * wrappers quiesce without publishing a competing handoff; {@link MainDisconnectScope#close()}
     * performs the single terminal transition afterward.
     */
    private static MainDisconnectScope beginPhysicalMainDisconnect(
            ServerGamePacketListenerImpl listener, MinecraftServer server, Runnable disconnect,
            DeferredPhysicalDisconnect deferred) {
        if (listener == null || server == null
                || !RegionalPlayerEntityTicksV2.isPhysicalServerThread(server)
                || !(listener instanceof AsyncIslandListenerAccess access)) {
            if (deferred != null) throw new IllegalStateException("A5 retained disconnect lost physical Main");
            return new MainDisconnectScope(null, null);
        }
        PlayerState state = access.fabrolia$asyncIslandPlayerState();
        if (deferred != null && deferred.state != state) {
            throw new IllegalStateException("A5 retained disconnect lost its listener state");
        }
        if (state == null) return new MainDisconnectScope(null, null);
        MainDisconnectScope scope = new MainDisconnectScope(state, listener);

        // Take the all-island cut before publishing mainDisconnectPending so no worker enters before
        // PlayerList.remove's lifecycle fence.
        boolean asyncLive = IslandCommands.requiresMainFence();
        boolean tookFence = asyncLive && IslandCommands.quiesceAllExcept(null);
        if (tookFence) MainFallbackStats.FENCES.increment("player disconnect");
        if (asyncLive && !tookFence && !IslandCommands.fenceWindowHeld()) {
            throw new IllegalStateException("A5 physical-Main disconnect could not establish its Main fence");
        }
        scope.releaseGlobalFence = tookFence;

        try {
            // Settle any pearl that landed before close so logout saves the new position.
            if (listener.player instanceof PearlOwnerSessionAccess owner)
                owner.fabrolia$pearlLandings().settle();
            synchronized (state) {
                ServerPlayer player = listener.player;
                if (access.fabrolia$asyncIslandPlayerState() != state
                        || player == null || player.connection != listener
                        || state.listenerGate != null && state.listenerGate != listener) {
                    throw new IllegalStateException("A5 physical-Main disconnect crossed listener identity");
                }
                state.listenerGate = listener;
                IslandPlayerTurnSession.View view = state.session.view();
                IslandPlayerTurnSession.Phase phase = view.phase();
                if (phase == IslandPlayerTurnSession.Phase.DISCONNECTED) {
                    if (!isExactCleanTerminalDisconnectLocked(state, player, listener)) {
                        throw new IllegalStateException(
                                "A5 physical-Main disconnect observed an unauthenticated terminal session");
                    }
                    scope.skipBody = true;
                    return scope;
                }
                PendingLate pending = state.pendingRealLate;
                boolean entered = isEnteredPlayerBodyPhase(phase);
                if (deferred != null) {
                    if (state.deferredPhysicalDisconnect != deferred || pending != null || entered
                            || !state.mainDisconnectPending) {
                        throw new IllegalStateException("A5 retained disconnect lost its completed late slot");
                    }
                    state.deferredPhysicalDisconnect = null;
                } else if (state.deferredPhysicalDisconnect != null) {
                    // Reject duplicate direct/modded disconnect ahead of the retained invocation.
                    scope.skipBody = true;
                    return scope;
                } else if (pending != null) {
                    IslandRegistry.PIsland source = (IslandRegistry.PIsland) pending.owner.islandIdentity();
                    boolean parked = entered && pending.matchesSourceOwnerLocked(source)
                            && (state.session.isAwaitingRealLate(pending.permit)
                                || state.session.isRunningRealLate(pending.permit))
                            && (source.claimHolder instanceof RegionWorkerThread
                                && IslandCommands.mainFenceOwns(source)
                                || source.riddenLend instanceof AtomicInteger lend
                                && lend.get() == IslandCommands.LEND_LENT && IslandCommands.mainHolds(source));
                    boolean transferred = !entered && pending.mainListenerMarker != null
                            && pending.mainListenerAdmission != null
                            && (phase == IslandPlayerTurnSession.Phase.MAIN
                                || view.owner() != null && view.owner().matchesExactly(pending.owner))
                            && (state.mainIngressHandlerActive
                                || state.mainIngress.contains(pending.mainListenerMarker));
                    if (pending.listener != listener || !parked && !transferred
                            || state.mainDisconnectPending) {
                        throw new IllegalStateException("A5 physical disconnect crossed an unauthenticated late slot");
                    }
                    state.deferredPhysicalDisconnect =
                            new DeferredPhysicalDisconnect(state, listener, server, disconnect);
                    state.mainDisconnectPending = true;
                    state.eligible = false;
                    scope.skipBody = true;
                    return scope;
                }
                if (entered) {
                    throw new IllegalStateException("A5 physical-Main disconnect crossed entered player phase " + phase);
                }
                if (state.terminalDisconnectListener != null || state.terminalDisconnectPlayer != null) {
                    throw new IllegalStateException("A5 live listener retained a terminal disconnect receipt");
                }
                if (state.mainDisconnectPending) {
                    if (deferred == null) {
                        throw new IllegalStateException("A5 physical-Main disconnect was armed twice");
                    }
                } else {
                    state.mainDisconnectPending = true;
                }
                state.eligible = false;
                scope.terminalizationArmed = true;
                return scope;
            }
        } catch (Throwable publicationFailure) {
            Throwable failure = publishFatalFailure(publicationFailure);
            if (scope.releaseGlobalFence) {
                scope.releaseGlobalFence = false;
                failure = IslandCommands.releaseAllExcept(failure);
            }
            FailStops.rethrow(publishFatalFailure(failure));
            return scope;
        }
    }

    /** Run one exact physical-Main disconnect body under its full terminal scope. */
    public static void runPhysicalMainDisconnect(
            ServerGamePacketListenerImpl listener, MinecraftServer server, Runnable disconnect) {
        runPhysicalMainDisconnect(listener, server, disconnect, null);
    }

    private static void runPhysicalMainDisconnect(ServerGamePacketListenerImpl listener,
            MinecraftServer server, Runnable disconnect, DeferredPhysicalDisconnect deferred) {
        Objects.requireNonNull(disconnect, "disconnect");
        if (server == null || !RegionalPlayerEntityTicksV2.isPhysicalServerThread(server)) {
            throw new IllegalStateException("A5 physical disconnect body missed physical Main");
        }
        if (NetherPortalPlayerAccess.deferDisconnect(listener,
                () -> runPhysicalMainDisconnect(listener, server, disconnect, deferred))) return;
        if (deferred == null) noteDisconnectAfterIslandListener(listener, server);
        MainDisconnectScope scope = beginPhysicalMainDisconnect(listener, server, disconnect, deferred);
        scope.execute(disconnect);
    }

    /**
     * Drains routed mutations accepted before disconnect under the disconnect's Main fence (e.g.
     * {@code /player Bot dropStack all} followed by {@code /kill Bot} in the same tick).
     */
    private static void runRoutedBeforeDisconnect(PlayerState state, ServerGamePacketListenerImpl listener) {
        while (true) {
            InboundPacket next;
            synchronized (state) {
                next = pollRoutedMutationLocked(state);
            }
            if (next == null) return;
            RoutedMutationPacket mutation = (RoutedMutationPacket) next.packet();
            try {
                mutation.run(listener);
            } catch (Exception failure) {
                if (!vanillaContainsPacketFailure(failure)) throw failure;
                logInProcessFailure(mutation, failure);
            }
        }
    }

    /** State lock: takes the oldest routed mutation out of ingress, past packets ahead of it. */
    private static InboundPacket pollRoutedMutationLocked(PlayerState state) {
        if (state.routedIngressCount == 0) return null;
        for (var entries = state.mainIngress.iterator(); entries.hasNext(); ) {
            InboundPacket candidate = entries.next();
            if (!candidate.isRoutedMutation()) continue;
            entries.remove();
            accountRoutedRemovalLocked(state, candidate);
            return candidate;
        }
        throw new IllegalStateException("A5 routed ingress count without a routed entry");
    }

    private static void noteDisconnectAfterIslandListener(
            ServerGamePacketListenerImpl listener, MinecraftServer server) {
        if (listener == null || listener.player == null) return;
        PlayerState state = ((AsyncIslandListenerAccess) listener).fabrolia$asyncIslandPlayerState();
        if (state == null) return;
        synchronized (state) {
            if (state.connectedThroughPlayer == listener.player
                    && state.connectedThroughTick == server.getTickCount()) {
                DISCONNECTS_AFTER_ISLAND_LISTENER.increment();
            }
        }
    }

    private static void finishPhysicalMainDisconnect(PlayerState state, ServerGamePacketListenerImpl listener) {
        synchronized (state) {
            try {
                if (state.listenerGate != listener) {
                    throw new IllegalStateException("A5 physical-Main disconnect lost its listener gate");
                }
                if (!state.mainDisconnectPending) {
                    if (isExactCleanTerminalDisconnectLocked(state, listener.player, listener)) return;
                    throw new IllegalStateException("A5 physical-Main disconnect lost its pending receipt");
                }
                if (!terminalizeMainListenerLocked(state, listener)) {
                    // An existing handoff closer owns MAIN_HANDOFF -> MAIN and will terminalize on close.
                    IslandPlayerTurnSession.Phase phase = state.session.view().phase();
                    if (!isMainHandoffPhase(phase)) {
                        throw new IllegalStateException(
                                "A5 physical-Main disconnect could not terminalize phase " + phase);
                    }
                }
            } catch (Throwable failure) {
                FailStops.rethrow(publishFatalFailure(failure));
            }
        }
    }

    /** Caller holds state. Returns false only while the existing handoff owns close. */
    private static boolean terminalizeMainListenerLocked(
            PlayerState state, ServerGamePacketListenerImpl listener) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException("A5 listener terminalization without state lock");
        }
        ServerPlayer terminalPlayer = listener == null ? null : listener.player;
        if (!(listener instanceof AsyncIslandListenerAccess access)
                || access.fabrolia$asyncIslandPlayerState() != state
                || terminalPlayer == null || terminalPlayer.connection != listener
                || state.listenerGate != listener) {
            throw new IllegalStateException(
                    "A5 listener terminalization crossed its exact connection generation");
        }
        IslandPlayerTurnSession.View view = state.session.view();
        if (view.phase() == IslandPlayerTurnSession.Phase.DISCONNECTED) {
            if (isExactCleanTerminalDisconnectLocked(state, terminalPlayer, listener)) return true;
            throw new IllegalStateException(
                    "A5 listener terminalization observed an unauthenticated terminal session");
        }
        if (isMainHandoffPhase(view.phase())) return false;
        if (state.terminalDisconnectListener != null || state.terminalDisconnectPlayer != null
                || state.pendingRealLate != null || state.deferredPhysicalDisconnect != null) {
            throw new IllegalStateException(
                    "A5 physical disconnect terminalized before retiring its receipts");
        }
        IslandPlayerTurnSession.OwnerStamp owner = view.owner();
        boolean disconnected = owner == null
                ? state.session.disconnectMain()
                : state.session.disconnect(owner).isPresent();
        if (!disconnected) {
            throw new IllegalStateException("A5 listener terminalization rejected phase " + view.phase());
        }
        int lostRouted = state.routedIngressCount;
        if (lostRouted != 0) {
            FAILURES.add(lostRouted);
            LOGGER.error("A5 disconnect terminalized {} accepted routed player "
                            + "mutation(s) before commit", lostRouted);
        }
        verifyMainEntityOrdinalAccountingLocked(state);
        if (state.lateSkips != null && !state.lateSkips.isEmpty()) {
            SKIP_LATE_ABANDONED.add(state.lateSkips.size());
            SKIP_LATE_OPEN.add(-state.lateSkips.size());
            state.lateSkips.clear();
        }
        state.islandListeners.clear();
        state.islandListenerBody = null;
        state.islandListener = null;
        state.cutTurn = null;
        state.cutTurnOrdinal = null;
        if (!state.terminalMainCommands.isEmpty()) {
            throw new IllegalStateException("A5 listener terminalization reused a command receipt FIFO");
        }
        for (InboundPacket inbound : state.mainIngress) {
            if (!AsyncIslandPacketContinuations.isMainCommandPacket(inbound.packet())) continue;
            if (inbound.entityOrdinal() || inbound.isRoutedMutation() || inbound.listener() != listener) {
                throw new IllegalStateException("A5 terminal Main command capture found a corrupt marker");
            }
            state.terminalMainCommands.addLast(inbound.packet());
        }
        state.mainIngress.clear();
        state.mainInteractionPacket = null;
        while (state.predictedBlockChanges.poll() != null) {
            // Drop stale corrections for the terminal listener generation.
        }
        state.routedIngressCount = 0;
        state.causalRoutedCutoff = 0L;
        state.queuedIngressTask = null;
        state.mainIngressScheduled = false;
        state.mainEntityFallbackPending = false;
        state.mainEntityFallbackAdmitted = false;
        state.activeMainEntityFallback = null;
        state.owedMainEntityOrdinals = 0;
        state.fallbackEntityAfterHandoff = false;
        state.eligible = false;
        state.lifecycleInvalidated = false;
        state.auditedLifecycleMutationPending = false;
        state.hardLifecycleExitPending = false;
        state.deathLateLifecycleEpoch = -1L;
        state.lastIslandListenerPlayer = null;
        state.handoffSourceL = Long.MIN_VALUE;
        state.handoffSourceMainL = Long.MIN_VALUE;
        state.trackingTopologyGap = null;
        clearTrackingPublicationBindingLocked(state);
        IslandRegistry.PIsland listed = state.listedIsland;
        if (listed != null) listed.playerStates.remove(state);
        if (state.listedIsland == listed) state.listedIsland = null;
        state.terminalDisconnectPlayer = terminalPlayer;
        state.terminalDisconnectListener = listener;
        state.mainDisconnectPending = false;
        if (!isExactCleanTerminalDisconnectLocked(state, terminalPlayer, listener)) {
            throw new IllegalStateException(
                    "A5 listener terminalization did not publish its exact clean receipt");
        }
        scheduleFirstDeferredMainCommand(state, listener);
        if (lostRouted != 0) throw new AcceptedRoutedMutationLoss(lostRouted);
        return true;
    }

    /** Exact receipt for a committed terminal disconnect; checked only before an entity body enters. */
    private static boolean isExactCleanTerminalDisconnectLocked(
            PlayerState state, ServerPlayer player, ServerGamePacketListenerImpl listener) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException("A5 terminal disconnect receipt checked without state lock");
        }
        if (player == null || listener == null
                || !(listener instanceof AsyncIslandListenerAccess access)
                || access.fabrolia$asyncIslandPlayerState() != state
                || state.listenerGate != listener
                || state.terminalDisconnectListener != listener
                || state.terminalDisconnectPlayer != player
                || player.connection != listener || listener.player != player) {
            return false;
        }
        IslandPlayerTurnSession.View view = state.session.view();
        IslandPlayerTurnSession.OwnerStamp retainedOwner = view.owner();
        if (view.phase() != IslandPlayerTurnSession.Phase.DISCONNECTED
                || retainedOwner != null
                && (retainedOwner.playerIdentity() != player
                || retainedOwner.listenerIdentity() != listener)) {
            return false;
        }
        return !state.mainDisconnectPending
                && state.deferredPhysicalDisconnect == null
                && state.pendingRealLate == null
                && state.mainIngress.isEmpty()
                && !state.mainIngressScheduled
                && !state.mainEntityFallbackPending
                && !state.mainEntityFallbackAdmitted
                && state.activeMainEntityFallback == null
                && state.owedMainEntityOrdinals == 0
                && state.routedIngressCount == 0
                && state.causalRoutedCutoff == 0L
                && state.predictedBlockChanges.isEmpty()
                && !state.eligible
                && !state.lifecycleInvalidated
                && !state.auditedLifecycleMutationPending
                && !state.hardLifecycleExitPending
                && state.deathLateLifecycleEpoch == -1L
                && !state.fallbackEntityAfterHandoff
                && state.lastIslandListenerPlayer == null
                && state.trackingPublication.tracker() == null
                && state.trackingPublication.sessionEpoch() == -1L
                && state.trackingTopologyGap == null
                && state.listedIsland == null;
    }

    static boolean netherTerminalLocked(NetherPortalPlayerAccess.PlayerReservation reservation) {
        return isExactCleanTerminalDisconnectLocked(
                reservation.state, reservation.player, reservation.listener);
    }

    static PlayerState reserveNetherListener(ServerPlayer player) {
        PlayerState state = bindListenerIdentity(player.connection);
        if (state == null) throw new IllegalStateException("Nether player lacks listener sequencer");
        return state;
    }

    static void enqueueNetherMarkerLocked(NetherPortalPlayerAccess.PlayerReservation reservation) {
        PlayerState state = reservation.state;
        if (state.netherReservation != null) throw new IllegalStateException("Nether player already reserved");
        state.listenerGate = reservation.listener;
        state.mainIngress.addLast(reservation.marker);
        state.netherReservation = reservation;
        reservation.installed = true;
        armMainIngressIfRequiredLocked(state, reservation.listener);
        IslandPlayerTurnSession.View view = state.session.view();
        if (view.phase() == IslandPlayerTurnSession.Phase.ISLAND_READY
                && !netherOwnsQuarantinedSuffixLocked(state, reservation.player)) {
            MainFallbackStats.HANDOFFS.increment("nether portal");
            scheduleMainHandoffLocked(state, reservation.player, false);
        }
    }

    /** The portal continuation precedes this retained suffix; no older boundary is being skipped. */
    private static boolean netherOwnsQuarantinedSuffixLocked(PlayerState state, ServerPlayer player) {
        if (!Thread.holdsLock(state)) throw new IllegalStateException("Nether FIFO cut without state lock");
        var reservation = state.netherReservation;
        return reservation != null && reservation.player == player
                && reservation.listener == state.listenerGate
                && state.mainIngress.peekFirst() == reservation.marker
                && !state.session.hasQueuedPackets()
                && !state.mainIngressScheduled && !state.mainIngressHandlerActive
                && state.mainExecutionLeases == 0
                && !state.mainEntityFallbackPending && !state.mainEntityFallbackAdmitted
                && state.activeMainEntityFallback == null
                && !state.mainDisconnectPending && !state.lifecycleInvalidated
                && !state.auditedLifecycleMutationPending && !state.hardLifecycleExitPending
                && !state.fallbackEntityAfterHandoff && state.lifecycleMutationBodyDepth == 0
                && state.trackingTopologyGap == null;
    }

    static boolean netherSourceReadyLocked(NetherPortalPlayerAccess.PlayerReservation reservation) {
        PlayerState state = reservation.state;
        if (!netherOwnsQuarantinedSuffixLocked(state, reservation.player)) return false;
        IslandPlayerTurnSession.View view = state.session.view();
        IslandPlayerTurnSession.OwnerStamp owner = view.owner();
        return view.phase() == IslandPlayerTurnSession.Phase.ISLAND_READY
                && owner != null && owner.playerIdentity() == reservation.player
                && owner.listenerIdentity() == reservation.listener
                && owner.lifecycleEpoch() == reservation.lifecycle
                && owner.islandIdentity() == state.listedIsland;
    }

    /** Close only empty ownership bookkeeping under real source claims, never replay a Main body. */
    static boolean closeNetherSourceOwnerLocked(NetherPortalPlayerAccess.PlayerReservation reservation) {
        PlayerState state = reservation.state;
        if (state.session.view().phase() == IslandPlayerTurnSession.Phase.MAIN) return reservation.ready();
        if (!netherSourceReadyLocked(reservation)) return false;
        if (!NetherPortalTransfers.owns(reservation.player)) {
            throw new IllegalStateException("Nether empty-source handoff lacks its exact spatial claims");
        }
        var owner = state.session.view().owner();
        validateMainHandoffSource(owner, state.listedIsland);
        var handoff = state.session.prepareMainHandoff(owner).orElseThrow(
                () -> new IllegalStateException("Nether empty-source handoff lost its quiescent receipt"));
        Throwable failure = null;
        try {
            RegionScheduler.commitSuccessIfHealthy(() -> acceptPreparedMainHandoffLocked(state, handoff));
            finishMainHandoff(state, reservation.player, handoff, false);
        } catch (Throwable problem) {
            failure = publishFatalFailure(problem);
        }
        try {
            failure = containMainHandoffFailure(state, handoff, failure);
        } catch (Throwable cleanup) {
            failure = publishFatalFailure(FailStops.mergeFailure(failure, cleanup));
        }
        if (failure != null) FailStops.rethrow(publishFatalFailure(failure));
        return reservation.ready();
    }

    static void releaseNetherMarkerLocked(
            NetherPortalPlayerAccess.PlayerReservation reservation, boolean resume) {
        PlayerState state = reservation.state;
        if (state.netherReservation != reservation) {
            throw new IllegalStateException("Nether player reservation identity changed");
        }
        if (!state.mainIngress.removeFirstOccurrence(reservation.marker)
                && !netherTerminalLocked(reservation)) {
            throw new IllegalStateException("Nether player lost its FIFO marker");
        }
        state.netherReservation = null;
        reservation.installed = false;
        if (resume) {
            armMainIngressIfRequiredLocked(state, reservation.listener);
            scheduleFirstDeferredMainCommand(state, reservation.listener);
        }
    }

    /** A requested disconnect excludes new bodies until its physical callback commits. */
    private static boolean isExactPendingPreBodyDisconnectLocked(
            PlayerState state, ServerPlayer player,
            ServerGamePacketListenerImpl listener, IslandPlayerTurnSession.View view) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException("A5 pending disconnect receipt checked without state lock");
        }
        IslandPlayerTurnSession.OwnerStamp owner = view.owner();
        DeferredPhysicalDisconnect deferred = state.deferredPhysicalDisconnect;
        if (deferred != null) {
            return state.mainDisconnectPending && !state.eligible
                    && deferred.listener == listener && state.listenerGate == listener
                    && listener instanceof AsyncIslandListenerAccess access
                    && access.fabrolia$asyncIslandPlayerState() == state
                    && player != null && listener.player == player && player.connection == listener
                    && (owner == null || owner.listenerIdentity() == listener)
                    && !state.mainEntityFallbackAdmitted;
        }
        return isMainHandoffPhase(view.phase()) && state.mainDisconnectPending && !state.eligible
                && player != null && listener instanceof AsyncIslandListenerAccess access
                && access.fabrolia$asyncIslandPlayerState() == state
                && state.listenerGate == listener
                && player.connection == listener && listener.player == player
                && owner != null && owner.playerIdentity() == player
                && owner.listenerIdentity() == listener
                && state.terminalDisconnectPlayer == null
                && state.terminalDisconnectListener == null
                && !state.mainEntityFallbackAdmitted;
    }

    /** Consume one stale registry ordinal only after exact terminal publication. */
    private static boolean consumeExactTerminalPreBodyOrdinalLocked(
            PlayerState state, ServerPlayer player, ServerGamePacketListenerImpl listener) {
        if (!isExactCleanTerminalDisconnectLocked(state, player, listener)) return false;
        TERMINAL_PRE_BODY_CANCELLATIONS.increment();
        return true;
    }

    /**
     * Publishes an optional-mod player mutation onto the listener's ordered Main-ingress mailbox.
     * Returns false only if the player is outside the A5 envelope or A5 is inactive with no
     * remaining A5 obligation; true if appended or dropped on disconnect.
     */
    public static boolean enqueueRoutedMutation(ServerPlayer player, String operation,
                                                RoutedPlayerMutation mutation) {
        return offerRoutedMutation(player, operation, mutation, false) != ClientRoutedOffer.NOT_OWNED;
    }

    /** Client-driven variant of {@link #enqueueRoutedMutation}; drops beyond {@link #MAX_CLIENT_ROUTED_MUTATIONS}. */
    public static ClientRoutedOffer offerClientRoutedMutation(ServerPlayer player, String operation,
                                                              RoutedPlayerMutation mutation) {
        return offerRoutedMutation(player, operation, mutation, true);
    }

    private static ClientRoutedOffer offerRoutedMutation(ServerPlayer player, String operation,
                                                         RoutedPlayerMutation mutation,
                                                         boolean clientDriven) {
        Objects.requireNonNull(mutation, "mutation");
        if (player == null || !(player instanceof AsyncIslandPlayerAccess)
                || classifyPlayer(player) == null) {
            return ClientRoutedOffer.NOT_OWNED;
        }

        ServerGamePacketListenerImpl listener = player.connection;
        if (listener == null || listener.player != player) return ClientRoutedOffer.NOT_OWNED;
        RegionizedServer currentRuntime = player.level() instanceof ServerLevel level
                ? RegionScheduler.forLevel(level) : null;
        boolean venueActive = enabledForAsync(currentRuntime);
        PlayerState state = state(player);
        if (venueActive) {
            PlayerState bound = bindListenerState(listener);
            if (bound != null) state = bound;
        }
        if (state == null) throw new IllegalStateException("A5 could not bind a routed mutation state");
        String label = operation == null || operation.isBlank() ? "unknown" : operation;
        synchronized (state) {
            IslandPlayerTurnSession.View view = state.session.view();
            if (!venueActive && view.phase() == IslandPlayerTurnSession.Phase.MAIN
                    && !hasOwnerAdmissionCutLocked(state)) {
                return ClientRoutedOffer.NOT_OWNED;
            }
            if (view.phase() == IslandPlayerTurnSession.Phase.DISCONNECTED || state.mainDisconnectPending) {
                return ClientRoutedOffer.DROPPED;
            }
            if (state.listenerGate != null && state.listenerGate != listener) {
                throw new IllegalStateException("A5 routed mutation crossed listener identity");
            }
            if (clientDriven && state.routedIngressCount >= MAX_CLIENT_ROUTED_MUTATIONS) {
                droppedClientRoutedMutation(player, label);
                return ClientRoutedOffer.DROPPED;
            }
            if (state.routedIngressCount >= MAX_ROUTED_MUTATIONS) {
                throw new IllegalStateException(
                        "A5 routed mutation FIFO exceeded " + MAX_ROUTED_MUTATIONS + " entries");
            }
            long sequence = state.nextRoutedSequence;
            if (sequence <= 0L || sequence == Long.MAX_VALUE) {
                throw new IllegalStateException("A5 routed mutation sequence exhausted");
            }
            state.nextRoutedSequence = sequence + 1L;
            state.routedIngressCount++;
            InboundPacket inbound = new InboundPacket(
                    new RoutedMutationPacket(state, player, label, mutation, clientDriven),
                    listener, sequence);
            enqueueMainIngressLocked(state, listener, inbound);
            if (isReentrantMainBodyPublisherLocked(state, player)) {
                // Reentrant publication by the active Main body commits before that body finishes,
                // promoting earlier routed sequences too to preserve routed FIFO.
                state.causalRoutedCutoff = sequence;
            }
            IslandPlayerTurnSession.OwnerStamp owner = view.owner();
            if (view.phase() == IslandPlayerTurnSession.Phase.ISLAND_READY
                    && owner != null
                    && owner.playerIdentity() instanceof ServerPlayer oldPlayer
                    && !netherOwnsQuarantinedSuffixLocked(state, oldPlayer)) {
                MainFallbackStats.HANDOFFS.increment("routed mutation");
                scheduleMainHandoffLocked(state, oldPlayer, false);
            }
            PACKETS_QUEUED.increment();
            return ClientRoutedOffer.ACCEPTED;
        }
    }

    private static void droppedClientRoutedMutation(ServerPlayer player, String label) {
        String name = player.getScoreboardName();
        ThrottledLog.warn(LOGGER, "a5-client-routed-drop", "drop",
                "Dropped a '{}' packet continuation of {}: more than {} are unprocessed "
                        + "(a vanilla client never sends that many)",
                label, name, MAX_CLIENT_ROUTED_MUTATIONS);
    }

    private enum MinecraftThreadCheck { YES, NO }

    private static MinecraftThreadCheck physicalMain(ServerPlayer player) {
        var server = player.level().getServer();
        return server != null && RegionalPlayerEntityTicksV2.isPhysicalServerThread(server)
                ? MinecraftThreadCheck.YES : MinecraftThreadCheck.NO;
    }

    /** Caller holds state; only the exact entered physical-Main body owns crossing. */
    private static boolean isReentrantMainBodyPublisherLocked(PlayerState state, ServerPlayer player) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException("A5 routed causal-authority read without state lock");
        }
        if (physicalMain(player) != MinecraftThreadCheck.YES) return false;
        if (state.mainIngressHandlerActive) return true;
        if (!state.mainEntityFallbackAdmitted
                || !Boolean.TRUE.equals(ParallelProcessor.IN_ENTITY_TICK.get())) {
            return false;
        }
        InboundPacket active = state.activeMainEntityFallback;
        return isActiveMainEntityOrdinalLocked(state, active) && fallbackPlayer(active) == player;
    }

    /** Carpet's fake maintenance modulo follows island L only inside its owner turn. */
    public static int carpetTickCount(int physicalTick) {
        TurnContext context = TURN.get();
        if (context == null || !isCarpetFake(context.player)) return physicalTick;
        return (int) context.island.domain.unitGameTime;
    }

    /**
     * Escapes Carpet's NPE catch-and-continue around its combined turn so a partial island failure
     * fail-stops instead of committing; installs the exact NPE as winner before wrapping.
     */
    public static RuntimeException translateCarpetCombinedFailure(
            ServerPlayer player, NullPointerException failure) {
        TurnContext context = TURN.get();
        if (context != null && context.player == player && !context.late && isCarpetFake(player)) {
            // Carpet catches a NullPointerException and goes on: select it here and leave with another type.
            Throwable winner = publishFatalFailure(failure);
            return new IllegalStateException(
                    "Carpet fake-player combined island turn failed partially", winner);
        }
        return failure;
    }

    /** Record an interaction-owner failure before vanilla's packet-error callback contains it. */
    public static IllegalStateException packetInteractionFailure(String message) {
        FAILURES.increment();
        return new IllegalStateException(message);
    }

    static String playerRefusal(ServerPlayer player) {
        if (player == null) return "player is absent";
        IslandPlayerTurnSession.PlayerKind kind = classifyPlayer(player);
        if (kind == null) return "unsupported ServerPlayer subclass " + player.getClass().getName();
        if (!(player.level() instanceof ServerLevel level)) return "not in a ServerLevel";
        return eligible(player, level, kind) ? null : "outside the current A5 player envelope";
    }

    public static long completedIslandTurns() {
        return REAL_LATE.sum() + CARPET_COMBINED.sum();
    }

    public static long replayedPacketCount() {
        return PACKETS_REPLAYED.sum();
    }

    public static String status() {
        return "islandEarly=" + REAL_EARLY.sum()
                + ", islandLate=" + REAL_LATE.sum()
                + ", carpetCombined=" + CARPET_COMBINED.sum()
                + ", packets=" + PACKETS_REPLAYED.sum() + "/" + PACKETS_QUEUED.sum()
                + ", mainFallbacks=" + MAIN_FALLBACKS.sum()
                + ", terminalPreBody=" + TERMINAL_PRE_BODY_CANCELLATIONS.sum()
                + ", replacementPreBody=" + REPLACEMENT_PRE_BODY_CANCELLATIONS.sum()
                + ", postPhysicsHandoffs=" + POST_PHYSICS_HANDOFFS.sum()
                + ", failures=" + FAILURES.sum();
    }

    /** Queries players rather than live islands because a merge may have retired the owning island. */
    static boolean anyIslandOwnsPlayer(MinecraftServer server) {
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            PlayerState state = player instanceof AsyncIslandPlayerAccess ? state(player) : null;
            if (state == null) continue;
            synchronized (state) {
                if (state.session.view().phase() == IslandPlayerTurnSession.Phase.ISLAND_READY
                        && !state.mainDisconnectPending) return true;
            }
        }
        return false;
    }

    /** Hands every player owned by an island of {@code rs} (including merged-away ones) to Main. */
    static void clearIslands(RegionizedServer rs) {
        for (IslandRegistry.PIsland island : rs.islandRegistry.islands()) clearIsland(island);
        for (ServerPlayer player : rs.level.getServer().getPlayerList().getPlayers()) {
            PlayerState state = player instanceof AsyncIslandPlayerAccess ? state(player) : null;
            IslandRegistry.PIsland owner = state == null ? null : state.listedIsland;
            if (owner != null && owner.retired && owner.level == rs.level) clearIsland(owner);
        }
    }

    /** Physical Main at the head of a frozen tick: lands pending handoffs before the tick's bodies. */
    static void landFrozenHandoffs(MinecraftServer server) {
        ArrayList<PlayerState> landed = new ArrayList<>();
        for (ServerPlayer player : server.getPlayerList().getPlayers().toArray(new ServerPlayer[0])) {
            PlayerState state = player instanceof AsyncIslandPlayerAccess ? state(player) : null;
            if (state == null) continue;
            MainHandoffContinuation closer;
            synchronized (state) {
                closer = isMainHandoffPhase(state.session.view().phase()) ? state.publishedCloser : null;
            }
            if (closer != null && closer.landEarly(PlayerTickOrder.WAIT_NANOS)) landed.add(state);
        }
        runQueuedIngress(landed);
    }

    /** Invalidate cached ownership after an async collapse or explicit gate-off fence. */
    public static void clearIsland(IslandRegistry.PIsland island) {
        if (island == null) return;
        if (island.pendingPlayerLate.peek() != null) {
            throw new IllegalStateException("A5 island clear crossed an owed vanilla listener tick");
        }
        for (PlayerState state : island.playerStates) {
            synchronized (state) {
                state.lifecycleInvalidated = true;
                IslandPlayerTurnSession.OwnerStamp owner = state.session.view().owner();
                Object identity = owner == null ? null : owner.playerIdentity();
                if (identity instanceof ServerPlayer player) {
                    if (state.mainDisconnectPending) {
                        // Keep the session disconnectible for the already-published disconnect task.
                        state.eligible = false;
                    } else {
                        if (state.session.view().phase() == IslandPlayerTurnSession.Phase.ISLAND_READY) {
                            MainFallbackStats.HANDOFFS.increment("island cleared");
                        }
                        scheduleMainHandoffLocked(state, player, false);
                    }
                } else {
                    state.eligible = false;
                    state.lifecycleInvalidated = false;
                    state.auditedLifecycleMutationPending = false;
                    state.hardLifecycleExitPending = false;
                    state.deathLateLifecycleEpoch = -1L;
                    island.playerStates.remove(state);
                    if (state.listedIsland == island) state.listedIsland = null;
                }
            }
        }
    }

    /** Quarantine begins after admission, not before this exact already-entered source E/L ends. */
    static boolean ownsPendingNetherTurn(Entity entity) {
        TurnContext context = TURN.get();
        if (context == null || context.player != entity
                || context.player.connection != context.owner.listenerIdentity()) return false;
        synchronized (context.state) {
            var reservation = context.state.netherReservation;
            IslandPlayerTurnSession.View view = context.state.session.view();
            return reservation != null && reservation.player == entity
                    && reservation.listener == context.player.connection
                    && view.owner() != null && view.owner().matchesExactly(context.owner)
                    && (context.late
                    ? view.phase() == IslandPlayerTurnSession.Phase.LATE_RUNNING
                    : view.phase() == IslandPlayerTurnSession.Phase.EARLY_RUNNING);
        }
    }

    /** Exact player turn or the sole coordinator retaining its live island claim. */
    static boolean ownsLifecycleMutation(ServerPlayer player) {
        if (NetherPortalPlayerAccess.owns(player)) return true;
        TurnContext context = TURN.get();
        if (context != null && context.player == player
                && context.owner.playerIdentity() == player
                && context.owner.islandIdentity() == context.island) {
            return true;
        }
        if (!(Thread.currentThread() instanceof RegionWorkerThread worker)
                || !(player instanceof AsyncIslandPlayerAccess)) {
            return false;
        }
        IslandPlayerTurnSession.View view = state(player).session.view();
        IslandPlayerTurnSession.OwnerStamp owner = view.owner();
        if (owner == null || owner.playerIdentity() != player
                || owner.listenerIdentity() != player.connection
                || !(owner.islandIdentity() instanceof IslandRegistry.PIsland island)
                || owner.islandId() != island.id || owner.islandGeneration() != island.gen
                || owner.domainIdentity() != island.domain || island.retired) {
            return false;
        }
        // Live coordinates can cross a cell mid-turn; adjacency alone cannot authorize a second worker.
        if (view.phase() == IslandPlayerTurnSession.Phase.EARLY_RESERVED
                || view.phase() == IslandPlayerTurnSession.Phase.EARLY_RUNNING
                || view.phase() == IslandPlayerTurnSession.Phase.LATE_RUNNING) {
            return false;
        }
        ServerLevel level = player.level();
        RegionizedServer rs = RegionScheduler.forLevel(level);
        if (rs == null || !rs.asyncActive || island.domainLevel() != level
                || !RegionScheduler.ownsRuntimeGeneration(rs)) {
            return false;
        }
        Region current = worker.currentRegion;
        if (current == null) {
            return worker.currentDomain == island.domain
                    && RegionScheduler.ownsCurrentContext(level, player.blockPosition());
        }
        if (current.currentWorker() != worker || !rs.ownsRegion(current)
                || current.domain != island.domain
                || !(player instanceof RegionKeyed keyed)) {
            return false;
        }
        Region indexed = rs.regionizer().peekByGridKey(keyed.fabrolia$getRegionKey());
        if (indexed == null || indexed.domain != island.domain
                || !neighboringLifecycleCell(current.gridKey, indexed.gridKey)
                || !neighboringLifecycleCell(current.gridKey,
                        rs.regionizer().grid.keyFor(player.chunkPosition()))) {
            return false;
        }
        // In the serial post-join entity pass, ColorGate eligibility is false; the exclusive phase scope
        // authorizes lifecycle mutations (e.g. a mob killing an island player).
        if (IslandEntityPhaseScope.owns(current)) return true;
        EpochDomain domain = island.domain;
        long epoch = domain.epoch;
        return FabroliaConfig.useRegionColorGate()
                && domain.entityDispatchPublication.isAccepted()
                && domain.entityDispatchCutEpoch == epoch
                && domain.dispatchedEpoch == epoch
                && current.groupedEpoch == epoch
                && ColorGate.eligible(current, rs);
    }

    private static boolean neighboringLifecycleCell(long source, long target) {
        return Math.abs((long) (int) source - (int) target) <= 1L
                && Math.abs((long) (int) (source >>> 32) - (int) (target >>> 32)) <= 1L;
    }

    /** True inside a lifecycle body that already ends this player's old state for their island. */
    static boolean hardLifecycleBodyRunning(ServerPlayer player) {
        if (!(player instanceof AsyncIslandPlayerAccess)) return false;
        PlayerState state = state(player);
        synchronized (state) {
            return state.lifecycleMutationBodyDepth != 0 && state.hardLifecycleExitPending;
        }
    }

    /** Allocates an exact state token before any lifecycle depth is changed. */
    static LifecycleBodyToken prepareLifecycleMutationBody(ServerPlayer player) {
        if (!(player instanceof AsyncIslandPlayerAccess)) {
            throw new IllegalStateException("A5 lifecycle body marker requires player state access");
        }
        return new LifecycleBodyToken(state(player));
    }

    /** Arms the wrapper-body completion edge before its handoff can be published. */
    static void beginLifecycleMutationBody(LifecycleBodyToken token) {
        if (token == null) throw new IllegalArgumentException("A5 lifecycle body token is required");
        PlayerState state = token.state;
        synchronized (state) {
            if (token.armed) throw new IllegalStateException("A5 lifecycle body token armed twice");
            if (state.lifecycleMutationBodyDepth == Integer.MAX_VALUE) {
                throw new IllegalStateException("A5 lifecycle body depth overflow");
            }
            token.armed = true;
            state.lifecycleMutationBodyDepth++;
        }
    }

    /**
     * Retires a wrapper body; at zero depth stages its retained closer on {@code token} for
     * scope-wide publication, or cancels and rolls back on failure.
     */
    static Throwable finishLifecycleMutationBody(LifecycleBodyToken token, Throwable primary) {
        if (token == null) throw new IllegalArgumentException("A5 lifecycle body token is required");
        PlayerState state = token.state;
        MainHandoffContinuation closer = null;
        MainHandoffContinuation parked = null;
        Throwable lifecycleFailure = null;
        synchronized (state) {
            if (!token.armed || state.lifecycleMutationBodyDepth <= 0) {
                throw new IllegalStateException("A5 lifecycle body depth underflow");
            }
            if (primary != null) {
                state.lifecycleMutationFailure = FailStops.mergeFailure(
                        state.lifecycleMutationFailure, primary);
            }
            token.armed = false;
            state.lifecycleMutationBodyDepth--;
            if (state.lifecycleMutationBodyDepth == 0) {
                closer = state.pendingLifecycleHandoff;
                state.pendingLifecycleHandoff = null;
                parked = state.parkedCloser;
                state.parkedCloser = null;
                lifecycleFailure = state.lifecycleMutationFailure;
                state.lifecycleMutationFailure = null;
            }
        }
        // lifecycleMutationFailure already holds earlier primaries in monitor order; do not merge back.
        Throwable failure = lifecycleFailure == null ? primary : lifecycleFailure;
        if (parked != null) {
            // Requeue even after failure so its own run reports W and rolls its handoff back.
            try {
                parked.requeueAfterLifecycleBody();
            } catch (Throwable requeueFailure) {
                failure = cancelAndAbortMainHandoff(parked,
                        FailStops.mergeFailure(failure, requeueFailure));
            }
        }
        if (closer == null) return failure;
        if (failure != null) return cancelAndAbortMainHandoff(closer, failure);
        if (token.completedHandoff != null) {
            return cancelAndAbortMainHandoff(closer, new IllegalStateException(
                    "A5 lifecycle token staged two Main handoff continuations"));
        }
        token.completedHandoff = closer;
        return null;
    }

    /** Publishes one physical-Main batch for all staged closers, or cancels all on any failure. */
    static Throwable finishLifecycleHandoffPublications(
            List<LifecycleBodyToken> tokens, int markedBodyCount, Throwable primary) {
        Throwable failure = primary;
        LifecycleHandoffBatch batch = null;
        if (failure == null) {
            try {
                MinecraftServer server = null;
                int ready = 0;
                for (int index = 0; index < markedBodyCount; index++) {
                    MainHandoffContinuation closer = tokens.get(index).completedHandoff;
                    if (closer == null) continue;
                    if (server != null && server != closer.server) {
                        throw new IllegalStateException(
                                "one A5 lifecycle scope staged closers for different servers");
                    }
                    server = closer.server;
                    ready++;
                }
                if (ready == 0) return null;
                batch = new LifecycleHandoffBatch(server, tokens, markedBodyCount, ready);
                RegionScheduler.throwWorkerFailureIfAny();
                boolean owed = batch.owesCurrentTick();
                batch.publishOnce();
                if (owed && RegionalPlayerEntityTicksV2.isPhysicalServerThread(server)) OWED_BATCHES.addLast(batch);
                return null;
            } catch (Throwable publicationFailure) {
                failure = publicationFailure;
            }
        }
        failure = publishFatalFailure(failure);
        Throwable contained = batch == null
                ? cancelStagedLifecycleHandoffs(tokens, markedBodyCount, failure)
                : batch.cancelAndAbortAll(failure);
        return publishFatalFailure(contained);
    }

    /** Monotonic lifecycle update for an installed tracker receipt. */
    private static void updateTrackingTopologyGapForLifecycleLocked(
            PlayerState state, RegionalPlayerEntityTicksV2.LifecycleMutationKind kind) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException("A5 topology-gap lifecycle update without state lock");
        }
        TrackingTopologyGap receipt = state.trackingTopologyGap;
        if (receipt == null) return;
        if (kind == RegionalPlayerEntityTicksV2.LifecycleMutationKind.SOFT_HANDOFF) {
            if (receipt.publicationDisposition != TrackingPublicationDisposition.SUPPRESSED) {
                receipt.publicationDisposition = TrackingPublicationDisposition.OWED;
            }
        } else {
            receipt.publicationDisposition = TrackingPublicationDisposition.SUPPRESSED;
        }
    }

    /**
     * Central lifecycle bridge (caller owns this A5 unit or holds the Main fence): defers in-body
     * invalidation until body exit, or starts the ordered Main handoff immediately when quiescent.
     */
    static void invalidateForLifecycleMutation(
            ServerPlayer player, RegionalPlayerEntityTicksV2.LifecycleMutationKind kind) {
        if (kind == null) throw new IllegalArgumentException("A5 lifecycle mutation kind is required");
        if (!(player instanceof AsyncIslandPlayerAccess)) return;
        PlayerState state = state(player);
        boolean betweenHalves = false;
        synchronized (state) {
            IslandPlayerTurnSession.View view = state.session.view();
            betweenHalves = view.owner() != null
                    && view.phase() == IslandPlayerTurnSession.Phase.EARLY_DONE;
            if (view.owner() == null) {
                updateTrackingTopologyGapForLifecycleLocked(state, kind);
                state.eligible = false;
                state.lifecycleInvalidated = false;
                state.auditedLifecycleMutationPending = false;
                state.hardLifecycleExitPending = false;
                state.deathLateLifecycleEpoch = -1L;
                IslandRegistry.PIsland listed = state.listedIsland;
                if (listed != null) listed.playerStates.remove(state);
                if (state.listedIsland == listed) state.listedIsland = null;
                return;
            }
            state.lifecycleInvalidated = true;
            state.auditedLifecycleMutationPending = true;
            if (kind == RegionalPlayerEntityTicksV2.LifecycleMutationKind.HARD_EXIT) {
                state.hardLifecycleExitPending = true;
                state.deathLateLifecycleEpoch = -1L;
            } else if (kind == RegionalPlayerEntityTicksV2.LifecycleMutationKind.DEATH) {
                if (state.hardLifecycleExitPending) {
                    // A second hard origin cannot borrow the first death authority.
                    state.deathLateLifecycleEpoch = -1L;
                } else {
                    long lifecycle = ((PlayerTickPhaseStamp) player).fabrolia$playerLifecycleEpoch();
                    if (lifecycle == Long.MAX_VALUE) {
                        throw new IllegalStateException("A5 death lifecycle epoch exhausted");
                    }
                    state.hardLifecycleExitPending = true;
                    state.deathLateLifecycleEpoch = lifecycle + 1L;
                }
            }
            updateTrackingTopologyGapForLifecycleLocked(state, kind);
            if (state.mainDisconnectPending) {
                state.eligible = false;
                return;
            }
            TurnContext turn = TURN.get();
            if (shouldArmLifecycleFallback(
                    turn != null && turn.player == player,
                    turn != null && turn.late,
                    turn != null && turn.serverPlayerTickEntered)) {
                state.fallbackEntityAfterHandoff = true;
            }
            IslandPlayerTurnSession.Phase phase = view.phase();
            if (phase == IslandPlayerTurnSession.Phase.ISLAND_READY || isMainHandoffPhase(phase)) {
                if (phase == IslandPlayerTurnSession.Phase.ISLAND_READY) {
                    MainFallbackStats.HANDOFFS.increment("lifecycle mutation");
                }
                boolean owes = phase == IslandPlayerTurnSession.Phase.ISLAND_READY
                        && owesCurrentTickLocked(state, turn != null && turn.player == player);
                if (ClockTrace.ENABLED) {
                    ClockTrace.lifecycle(player, String.valueOf(kind), String.valueOf(phase),
                            state.lastIslandTurnL, owes);
                }
                if (scheduleMainHandoffLocked(state, player, false) && owes) {
                    oweHandoffTickLocked(state, player);
                }
            }
        }
        if (betweenHalves && kind == RegionalPlayerEntityTicksV2.LifecycleMutationKind.SOFT_HANDOFF) {
            logLifecycleMutationBetweenHalves(player, kind);
        }
    }

    private static final AtomicLong BETWEEN_HALVES_LOG_NANOS = new AtomicLong(Long.MIN_VALUE);
    private static final LongAdder BETWEEN_HALVES_MUTATIONS = new LongAdder();

    private static void logLifecycleMutationBetweenHalves(
            ServerPlayer player, RegionalPlayerEntityTicksV2.LifecycleMutationKind kind) {
        BETWEEN_HALVES_MUTATIONS.increment();
        long now = System.nanoTime();
        long last = BETWEEN_HALVES_LOG_NANOS.get();
        if (last != Long.MIN_VALUE && now - last < 60_000_000_000L) return;
        if (!BETWEEN_HALVES_LOG_NANOS.compareAndSet(last, now)) return;
        LOGGER.warn("A5 {} lifecycle mutation of {} between its early and late half on {} "
                        + "({} so far); the late half hands the player to Main",
                kind, player.getScoreboardName(), Thread.currentThread().getName(),
                BETWEEN_HALVES_MUTATIONS.sum(),
                new Throwable("origin of the lifecycle mutation"));
    }

    static final LongAdder LAND_WAITS = new LongAdder();
    static final LongAdder LAND_WAIT_NANOS = new LongAdder();
    static final AtomicLong LAND_WAIT_MAX_NANOS = new AtomicLong();
    static final LongAdder LAND_TIMEOUTS = new LongAdder();
    /** Landings skipped inside a success body, fence window, or held claim. */
    static final LongAdder LAND_SKIPS = new LongAdder();

    /**
     * Physical Main before the connection tick and at the post-tick boundary: lands owed handoffs,
     * cut turns, skipped listener turns, and pending Main-ticked entity/listener bodies within
     * {@link PlayerTickOrder#WAIT_NANOS} (or without waiting for non-blocking riders).
     */
    static void landBeforeConnections(MinecraftServer server) {
        if (server == null || !RegionalPlayerEntityTicksV2.isPhysicalServerThread(server)) return;
        if (RegionWorkerPool.currentThreadCausalOwnerOrNull() != null
                || IslandCommands.fenceWindowHeld()
                || IslandCommands.mainHoldsAnyClaim()) {
            LAND_SKIPS.increment();
            return;
        }
        boolean blocking = false;
        LifecycleHandoffBatch batch;
        while ((batch = OWED_BATCHES.pollFirst()) != null) {
            if (batch.landEarly()) {
                LANDED_HANDOFFS.increment();
                blocking = true;
            }
        }
        long t = MainClock.tick();
        // Land cut turns of T so their packets and entity body run before the connection tick's doTick.
        ArrayList<MainHandoffContinuation> cut = null;
        ArrayList<PlayerState> cutStates = null;
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (!(player instanceof AsyncIslandPlayerAccess)) continue;
            PlayerState state = state(player);
            synchronized (state) {
                MainHandoffContinuation closer = state.cutTurnCloser;
                if (closer == null) continue;
                state.cutTurnCloser = null;
                if (t == Long.MIN_VALUE || state.cutTurnL != t) {
                    CUT_TURN_STALE.increment();
                    continue;
                }
                IslandPlayerTurnSession.Phase phase = state.session.view().phase();
                if (!isMainHandoffPhase(phase)) {
                    // Task queue already ran the closer; Main still owes the listener tick of T.
                    if (phase == IslandPlayerTurnSession.Phase.MAIN && state.lastIslandTurnL != t) {
                        state.owedHandoffListenerL = t;
                        blocking = true;
                    }
                    continue;
                }
                if (cut == null) {
                    cut = new ArrayList<>(2);
                    cutStates = new ArrayList<>(2);
                }
                cut.add(closer);
                cutStates.add(state);
            }
        }
        if (cut != null) {
            for (int i = 0; i < cut.size(); i++) {
                if (cut.get(i).landEarly(PlayerTickOrder.WAIT_NANOS)) {
                    PlayerState state = cutStates.get(i);
                    synchronized (state) {
                        state.owedHandoffListenerL = t;
                    }
                    LANDED_CUT_TURNS.increment();
                    blocking = true;
                } else {
                    CUT_TURN_MISSES.increment();
                }
            }
        }
        // Wait for listener ticks skipped in favour of an island turn; unresolved ones stay armed in lateSkips.
        ArrayList<PlayerState> skipped = null;
        ArrayList<IslandRegistry.PIsland> skippedVenues = null;
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (!(player instanceof AsyncIslandPlayerAccess)) continue;
            PlayerState state = state(player);
            synchronized (state) {
                lateSkipResolveAtLanding(state);
                if (state.connSkippedL == Long.MIN_VALUE) continue;
                if (state.lastIslandTurnL == state.connSkippedL) {
                    SKIP_ISLAND_RAN.increment();
                    clearConnSkipLocked(state);
                    continue;
                }
                if (state.connSkippedL != t) {
                    lateSkipLocked(state, venueIslandOf(player), "sweep");
                    clearConnSkipLocked(state);
                    continue;
                }
            }
            if (skipped == null) {
                skipped = new ArrayList<>(2);
                skippedVenues = new ArrayList<>(2);
            }
            skipped.add(state);
            skippedVenues.add(venueIslandOf(player));
        }
        if (skipped != null) {
            // Land handoffs that post the entity body itself before waiting on the skipped turn.
            if (landSkipHandoffs(server, t, true)) blocking = true;
            waitForSkippedTurns(skipped, skippedVenues, t);
        }
        if (landSkipHandoffs(server, t, false)) blocking = true;
        ArrayList<PlayerState> landed = null;
        // Snapshot the player list: landed ingress tasks (respawn/kick/ban) mutate PlayerList.players.
        List<ServerPlayer> listed = server.getPlayerList().getPlayers();
        boolean ranIngress = false;
        for (ServerPlayer player : listed.toArray(new ServerPlayer[0])) {
            if (ranIngress && !listed.contains(player)) continue;
            if (!(player instanceof AsyncIslandPlayerAccess)) continue;
            PlayerState state = state(player);
            MainIngressTask task;
            synchronized (state) {
                if (state.session.view().phase() != IslandPlayerTurnSession.Phase.MAIN) continue;
                task = state.queuedIngressTask;
                InboundPacket head = state.mainIngress.peekFirst();
                boolean owed = t != Long.MIN_VALUE
                        && (state.owedHandoffEntityL == t || state.owedHandoffListenerL == t);
                // A portal transfer in flight orders the listener tick behind its own marker.
                boolean listenerQueued = state.netherReservation == null && listenerTickQueuedLocked(state);
                if (!owed && !listenerQueued && (task == null || head == null || !isMainEntityOrdinal(head))) {
                    continue;
                }
                if (owed || listenerQueued || player.isDeadOrDying()) blocking = true;
            }
            if (task != null) {
                ranIngress = true;
                task.run();
                LANDED_INGRESS.increment();
            }
            if (landed == null) landed = new ArrayList<>(2);
            landed.add(state);
        }
        if (landed == null) return;
        long start = System.nanoTime();
        boolean waited = false;
        while (true) {
            RegionScheduler.drainMainSyncOutOfPhase();
            runQueuedIngress(landed);
            if (!entityBodyPending(landed) && !listenerTickPending(landed)) break;
            long now = System.nanoTime();
            if (!blocking) break;
            if (now - start > PlayerTickOrder.WAIT_NANOS) {
                LAND_TIMEOUTS.increment();
                break;
            }
            waited = true;
            IslandCommands.drainMainChunkServices();
            IslandCommands.drainRoutedBatchUntil(start + PlayerTickOrder.WAIT_NANOS);
            LockSupport.parkNanos(20_000L);
        }
        if (waited) {
            long spent = System.nanoTime() - start;
            LAND_WAITS.increment();
            LAND_WAIT_NANOS.add(spent);
            LAND_WAIT_MAX_NANOS.accumulateAndGet(spent, Math::max);
        }
    }

    /**
     * Lands Main-handoff continuations early during tick {@code t}'s landing: when {@code beforeSkipWait}
     * is true, those whose handoff posts the entity body of {@code t}; otherwise those with a listener
     * tick of {@code t} queued behind a pending entity body ({@link PlayerState#handoffQueuedL}).
     */
    private static boolean landSkipHandoffs(MinecraftServer server, long t, boolean beforeSkipWait) {
        ArrayList<MainHandoffContinuation> closers = null;
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (!(player instanceof AsyncIslandPlayerAccess)) continue;
            PlayerState state = state(player);
            synchronized (state) {
                boolean handoff = isMainHandoffPhase(state.session.view().phase());
                if (beforeSkipWait) {
                    if (state.connSkippedL != t || !handoff || !state.fallbackEntityAfterHandoff) continue;
                } else {
                    long q = state.handoffQueuedL;
                    if (q == Long.MIN_VALUE) continue;
                    state.handoffQueuedL = Long.MIN_VALUE;
                    if (q != t) {
                        if (handoff) SKIP_HANDOFF_MISSES.increment();
                        continue;
                    }
                    if (!handoff) continue;
                }
                MainHandoffContinuation closer = state.publishedCloser;
                if (closer == null) {
                    SKIP_HANDOFF_MISSES.increment();
                    continue;
                }
                if (closers == null) closers = new ArrayList<>(2);
                closers.add(closer);
            }
        }
        if (closers == null) return false;
        boolean landed = false;
        for (MainHandoffContinuation closer : closers) {
            if (closer.landEarly(PlayerTickOrder.WAIT_NANOS)) {
                LANDED_SKIP_HANDOFFS.increment();
                if (beforeSkipWait) LANDED_SKIP_HANDOFFS_BEFORE_WAIT.increment();
                landed = true;
            } else {
                SKIP_HANDOFF_MISSES.increment();
            }
        }
        return landed;
    }

    /**
     * Waits up to {@link PlayerTickOrder#WAIT_NANOS} for each skipped player's island to run tick
     * {@code t}, fall back to a Main entity body, or end its unit (remaining skips move to {@code lateSkips}).
     */
    private static void waitForSkippedTurns(List<PlayerState> states,
                                            List<IslandRegistry.PIsland> venues, long t) {
        long start = System.nanoTime();
        boolean waited = false;
        boolean timedOut = false;
        while (true) {
            boolean pending = false;
            for (int i = 0; i < states.size(); i++) {
                PlayerState state = states.get(i);
                IslandRegistry.PIsland venue = venues.get(i);
                synchronized (state) {
                    if (state.connSkippedL != t) continue;
                    if (state.lastIslandTurnL == t) {
                        SKIP_ISLAND_RAN.increment();
                        clearConnSkipLocked(state);
                        continue;
                    }
                    if (!timedOut && (venue == null || venue.retired || venue.logicalTick >= t)
                            && queueListenerBehindMainBodyLocked(state, state.connSkippedListener,
                            state.connSkippedBody, t)) {
                        clearConnSkipLocked(state);
                        continue;
                    }
                    if (timedOut || venue == null || venue.retired || venue.logicalTick >= t) {
                        lateSkipLocked(state, venue, timedOut ? "timeout" : "unitEnded");
                        clearConnSkipLocked(state);
                        continue;
                    }
                }
                pending = true;
            }
            if (!pending) break;
            if (System.nanoTime() - start > PlayerTickOrder.WAIT_NANOS || !RegionScheduler.poolRunning()) {
                SKIP_TIMEOUTS.increment();
                timedOut = true;
                continue;
            }
            waited = true;
            RegionScheduler.throwWorkerFailureIfAny();
            IslandCommands.drainMainChunkServices();
            IslandCommands.drainRoutedBatchUntil(start + PlayerTickOrder.WAIT_NANOS);
            RegionScheduler.drainMainSyncOutOfPhase();
            LockSupport.parkNanos(20_000L);
        }
        if (waited) {
            long spent = System.nanoTime() - start;
            SKIP_WAITS.increment();
            SKIP_WAIT_NANOS.add(spent);
            SKIP_WAIT_MAX_NANOS.accumulateAndGet(spent, Math::max);
        }
    }

    private static IslandRegistry.PIsland venueIslandOf(ServerPlayer player) {
        if (!(player.level() instanceof ServerLevel level)) return null;
        RegionizedServer rs = RegionScheduler.forLevel(level);
        return rs == null ? null : rs.islandOwnerOfChunk(player.chunkPosition().pack());
    }

    private static void runQueuedIngress(List<PlayerState> states) {
        for (PlayerState state : states) {
            MainIngressTask task;
            synchronized (state) {
                task = state.queuedIngressTask;
            }
            if (task != null) {
                task.run();
                LANDED_INGRESS.increment();
            }
        }
    }

    private static boolean listenerTickPending(List<PlayerState> states) {
        for (PlayerState state : states) {
            synchronized (state) {
                if (listenerTickQueuedLocked(state)) return true;
            }
        }
        return false;
    }

    private static boolean listenerTickQueuedLocked(PlayerState state) {
        for (InboundPacket queued : state.mainIngress) {
            if (queued.listenerTick() != null) return true;
        }
        return false;
    }

    private static boolean entityBodyPending(List<PlayerState> states) {
        for (PlayerState state : states) {
            synchronized (state) {
                if (state.mainEntityFallbackPending) return true;
                InboundPacket head = state.mainIngress.peekFirst();
                if (head != null && isMainEntityOrdinal(head)) return true;
            }
        }
        return false;
    }

    /** True when a player between island turns on Main's clock still owes the current tick T. */
    private static boolean owesCurrentTickLocked(PlayerState state, boolean inTurn) {
        return !(Thread.currentThread() instanceof RegionWorkerThread)
                && OrderIds.islandsOnMainClock()
                && owesTick(inTurn, state.lastIslandTurnL, MainClock.tick());
    }

    /** Pure: a player on cadence between turns owes {@code mainTick} when {@code lastTurnL == mainTick - 1}. */
    static boolean owesTick(boolean inTurn, long lastTurnL, long mainTick) {
        return !inTurn && mainTick != Long.MIN_VALUE && lastTurnL != Long.MIN_VALUE && lastTurnL == mainTick - 1;
    }

    /**
     * Marks a handoff as owing Main's current tick T: queues its E ordinal and arms the listener
     * tick of T (or appends an already-skipped one); a duplicate island E of T is dropped in
     * {@link #markMainFallback}.
     */
    private static void oweHandoffTickLocked(PlayerState state, ServerPlayer player) {
        ServerGamePacketListenerImpl listener = player.connection;
        if (listener == null || listener.player != player
                || !isMainHandoffPhase(state.session.view().phase())) {
            return;
        }
        long t = MainClock.tick();
        enqueueMainIngressLocked(state, listener, newMainEntityOrdinalLocked(state, listener, player));
        appendSkippedListenerLocked(state, listener, APPEND_OWED_HANDOFF);
        state.owedHandoffEntityL = t;
        state.owedHandoffListenerL = t;
        HANDOFF_OWED_TICKS.increment();
    }

    /** Only an explicit pre-early-body mutation may request a replacement Main body. */
    static boolean shouldArmLifecycleFallback(
            boolean exactTurn, boolean late, boolean serverPlayerTickEntered) {
        return exactTurn && !late && !serverPlayerTickEntered;
    }

    private static ReplayDisposition replayReservedPackets(TurnContext context) {
        List<IslandPlayerTurnSession.PacketEnvelope<InboundPacket>> packets =
                context.state.session.takeIslandHeadPackets(context.permit)
                        .orElseThrow(() -> new IllegalStateException("A5 packet cutoff was already consumed"));
        if (packets.isEmpty()) return ReplayDisposition.CONTINUE_ENTITY;
        return replayReservedPackets(context, packets);
    }

    private static ReplayDisposition replayReservedPackets(TurnContext context,
            List<IslandPlayerTurnSession.PacketEnvelope<InboundPacket>> packets) {
        TurnContext replay = context;
        for (int index = 0; index < packets.size(); index++) {
            if (context.state.mainDisconnectPending) {
                restoreIslandReplaySuffix(context, packets, index, false);
                return ReplayDisposition.DISCONNECT;
            }
            if (explicitLifecycleMutationPending(context.state)) {
                restoreIslandReplaySuffix(context, packets, index, true);
                return ReplayDisposition.LIFECYCLE_HANDOFF;
            }
            if (packetSessionChanged(context)) {
                throw failIslandReplay(context, packets, index,
                        new IllegalStateException("A5 player session changed inside reserved packet replay"));
            }
            IslandPlayerTurnSession.PacketEnvelope<InboundPacket> envelope = packets.get(index);
            InboundPacket inbound = envelope.packet();
            if (inbound.listener != context.owner.listenerIdentity()
                    || context.player.connection != inbound.listener
                    || !envelope.owner().matchesExactly(context.owner)) {
                throw failIslandReplay(context, packets, index,
                        new IllegalStateException("stale A5 packet session reached owner replay"));
            }
            if (PACKET_REPLAY.get() != null) {
                throw failIslandReplay(context, packets, index,
                        new IllegalStateException("nested A5 packet replay"));
            }
            PACKET_REPLAY.set(replay);
            Throwable failure = null;
            int restoreFrom = -1;
            replay.packetBodyEntered = false;
            try {
                RegionScheduler.runSuccessBodyIfHealthy(() -> {
                    if (!context.state.session.enterIslandPacketBody(context.permit)) {
                        throw new IllegalStateException("A5 packet body lost its exact reserved claim");
                    }
                    if (AsyncIslandPacketPolicy.requiresMainInteraction(
                            inbound.packet, context.player, context.island)) {
                        synchronized (context.state) {
                            if (context.state.mainInteractionPacket != null) {
                                throw new IllegalStateException(
                                        "A5 interaction replaced an owed Main packet");
                            }
                            context.state.mainInteractionPacket = inbound;
                        }
                        MainFallbackStats.interactionPacket(inbound.packet);
                        return;
                    }
                    replay.packetBodyEntered = true;
                    handle(inbound.packet, inbound.listener);
                });
                if (replay.packetBodyEntered) {
                    RegionScheduler.runSuccessBodyIfHealthy(PACKETS_REPLAYED::increment);
                }
            } catch (RunningOnDifferentThreadException wrongThread) {
                // The packet may already have published work; only the untouched rest goes back.
                failure = publishFatalFailure(wrongThread);
                restoreFrom = replay.packetBodyEntered ? index + 1 : index;
            } catch (Throwable packetFailure) {
                failure = publishFatalFailure(packetFailure);
                restoreFrom = replay.packetBodyEntered ? index + 1 : index;
            }
            try {
                PACKET_REPLAY.remove();
            } catch (Throwable cleanup) {
                failure = publishFatalFailure(FailStops.mergeFailure(failure, cleanup));
                if (restoreFrom < 0) restoreFrom = index + 1;
            }
            if (restoreFrom >= 0) {
                try {
                    restoreIslandReplaySuffix(context, packets, restoreFrom, false);
                } catch (Throwable cleanup) {
                    failure = publishFatalFailure(FailStops.mergeFailure(failure, cleanup));
                }
            }
            if (failure != null) FailStops.rethrow(publishFatalFailure(failure));
            if (context.state.mainDisconnectPending) {
                restoreIslandReplaySuffix(context, packets, index + 1, false);
                return ReplayDisposition.DISCONNECT;
            }
            if (context.state.mainInteractionPacket == inbound) {
                // Packet has not entered; keep it and the untouched suffix in order for Main.
                restoreIslandReplaySuffix(context, packets, index, true);
                return ReplayDisposition.PACKET_HANDOFF;
            }
            if (explicitLifecycleMutationPending(context.state)) {
                restoreIslandReplaySuffix(context, packets, index + 1, true);
                return ReplayDisposition.LIFECYCLE_HANDOFF;
            }
            if (packetSessionChanged(context)) {
                throw failIslandReplay(context, packets, index + 1,
                        new IllegalStateException(
                                "A5 player session changed after an entered packet body"));
            }
        }
        return ReplayDisposition.CONTINUE_ENTITY;
    }

    /** Select W before restoring any never-entered suffix of an owned replay token. */
    private static RuntimeException failIslandReplay(
            TurnContext context, List<IslandPlayerTurnSession.PacketEnvelope<InboundPacket>> packets,
            int restoreFrom, Throwable candidate) {
        Throwable failure = publishFatalFailure(candidate);
        if (restoreFrom >= 0) {
            try {
                restoreIslandReplaySuffix(context, packets, restoreFrom, false);
            } catch (Throwable cleanup) {
                failure = publishFatalFailure(FailStops.mergeFailure(failure, cleanup));
            }
        }
        return AsyncIslandPlayerTicks.<RuntimeException>rethrowAs(publishFatalFailure(failure));
    }

    private static boolean packetSessionChanged(TurnContext context) {
        ServerGamePacketListenerImpl connection = context.player.connection;
        return connection == null
                || connection != context.owner.listenerIdentity()
                || connection.player != context.player;
    }

    private static boolean explicitLifecycleMutationPending(PlayerState state) {
        return state.auditedLifecycleMutationPending;
    }

    private static void restoreIslandReplaySuffix(
            TurnContext context, List<IslandPlayerTurnSession.PacketEnvelope<InboundPacket>> packets,
            int fromIndex, boolean oweEntityBody) {
        int bounded = Math.max(0, Math.min(fromIndex, packets.size()));
        synchronized (context.state) {
            if (bounded < packets.size()
                    && !context.state.session.restoreIslandHeadSuffix(
                    context.permit, packets.subList(bounded, packets.size()))) {
                throw new IllegalStateException("A5 could not restore the unhandled packet suffix");
            }
            context.state.lifecycleInvalidated = true;
            if (oweEntityBody && !context.serverPlayerTickEntered
                    && !context.state.mainDisconnectPending) {
                context.state.fallbackEntityAfterHandoff = true;
            }
        }
    }

    /**
     * Runs one packet under vanilla's {@code ListenerAndPacket.handle} contract: ordinary non-Fabrolia
     * exceptions are contained via {@link #onPacketError} (or logged for in-process packets); OOM
     * {@link ReportedException}, {@link Error}, wrong-thread sentinels, and Fabrolia failures fail-stop.
     */
    @SuppressWarnings({"rawtypes", "unchecked"})
    static void handle(Packet packet, PacketListener listener) {
        if (!vanillaHandlesQueuedPacket(packet, listener)) {
            LOGGER.debug("Ignoring packet due to disconnection: {}", packet);
            return;
        }
        try {
            packet.handle(listener);
        } catch (RunningOnDifferentThreadException wrongThread) {
            throw wrongThread;
        } catch (Exception failure) {
            if (!vanillaContainsPacketFailure(failure)) throw failure;
            if (packet instanceof InProcessListenerPacket) {
                logInProcessFailure(packet, failure);
                return;
            }
            onPacketError(listener, packet, failure);
        }
    }

    private static void logInProcessFailure(Packet<?> packet, Exception failure) {
        LOGGER.error("Failed to run {} of a player, continuing", packet.type(), failure);
    }

    /** 26.4 moved {@code onPacketError} to {@code PacketProcessor.Handler}, which every A5 listener is. */
    static void onPacketError(PacketListener listener, Packet<?> packet, Exception failure) {
        if (listener instanceof PacketProcessor.Handler handler) {
            handler.onPacketError(packet, failure);
            return;
        }
        throw PacketUtils.makeReportedException(failure, packet, listener);
    }

    /** Mirrors vanilla's closed-processor and {@code shouldHandleMessage} gates for queued client packets. */
    static boolean vanillaHandlesQueuedPacket(Packet<?> packet, PacketListener listener) {
        return packet instanceof InProcessListenerPacket
                || !vanillaPacketIngressClosed(listener) && listener.shouldHandleMessage(packet);
    }

    /**
     * True once vanilla has left its tick loop for {@code stopServer}: vanilla sets {@code stopped}
     * directly before the call and closes its {@link PacketProcessor} in the first statement, with
     * the loaders' stopping event (which drains queued tasks) running between the two.
     */
    static boolean vanillaPacketIngressClosed(PacketListener listener) {
        if (!(listener instanceof ServerCommonPacketListenerAccessor common)) return false;
        MinecraftServer server = common.fabrolia$getServer();
        return server != null && (server.isStopped()
                || ((PacketProcessorAccessor) server.packetProcessor()).fabrolia$isClosed());
    }

    public static boolean vanillaContainsPacketFailure(Exception failure) {
        if (failure instanceof ReportedException reported
                && reported.getCause() instanceof OutOfMemoryError) {
            return false;
        }
        if (RegionScheduler.workerFailureOrNull() != null) return false;
        return !raisedByFabrolia(failure);
    }

    /**
     * Runs a vanilla packet body inside Fabrolia's success-only routing/claim wrappers, catching
     * vanilla-contained exceptions inside so claims release normally and rethrowing them outside.
     */
    public static void runVanillaPacketBody(Consumer<Runnable> route, Runnable vanillaBody) {
        VanillaOutcome<Void> outcome = new VanillaOutcome<>();
        route.accept(() -> outcome.run(vanillaBody));
        outcome.get();
    }

    /**
     * True if {@code failure}, any cause, or any suppressed throwable has a Fabrolia type or first
     * non-library stack frame in Fabrolia code or a {@code fabrolia$} mixin method.
     */
    static boolean raisedByFabrolia(Throwable failure) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        ArrayDeque<Throwable> pending = new ArrayDeque<>();
        pending.add(failure);
        while (!pending.isEmpty() && seen.size() < 64) {
            Throwable current = pending.poll();
            if (!seen.add(current)) continue;
            if (current.getClass().getName().startsWith("com.axalotl.fabrolia.")) return true;
            for (StackTraceElement frame : current.getStackTrace()) {
                String owner = frame.getClassName();
                if (isLibraryFrame(owner)) continue;
                if (owner.startsWith("com.axalotl.fabrolia.")
                        || frame.getMethodName().contains("fabrolia$")) {
                    return true;
                }
                break;
            }
            if (current.getCause() != null) pending.add(current.getCause());
            Collections.addAll(pending, current.getSuppressed());
        }
        return false;
    }

    private static boolean isLibraryFrame(String owner) {
        return owner.startsWith("java.") || owner.startsWith("javax.")
                || owner.startsWith("jdk.") || owner.startsWith("sun.")
                || owner.startsWith("com.sun.") || owner.startsWith("it.unimi.dsi.fastutil.")
                || owner.startsWith("com.google.") || owner.startsWith("com.mojang.serialization.")
                || owner.startsWith("com.llamalad7.") || owner.startsWith("org.spongepowered.")
                // fabrolia.api collections throw the same contract exceptions for callers as the JDK ones they replace.
                || owner.startsWith("com.axalotl.fabrolia.api.");
    }

    /** Caller holds {@code state}. Shared attach/reuse cut for pending Main or lifecycle work. */
    static boolean hasOwnerAdmissionCutLocked(PlayerState state) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException("A5 owner-admission cut read without state lock");
        }
        return state.mainIngressScheduled || state.mainEntityFallbackPending
                || state.mainDisconnectPending || state.netherReservation != null
                || state.lifecycleMutationBodyDepth != 0
                || state.lifecycleInvalidated
                || state.trackingTopologyGap != null
                || !state.mainIngress.isEmpty();
    }

    private static IslandPlayerTurnSession.OwnerStamp ensureOwner(
            PlayerState state, ServerPlayer player, ServerGamePacketListenerImpl listener,
            RegionizedServer rs, IslandRegistry.PIsland island, EpochDomain domain,
            IslandPlayerTurnSession.PlayerKind kind) {
        if (listener == null) return null;
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException("A5 owner admission without state lock");
        }
        AsyncIslandListenerAccess listenerAccess = (AsyncIslandListenerAccess) listener;
        PlayerState previouslyBound = listenerAccess.fabrolia$asyncIslandPlayerState();
        if (previouslyBound != null && previouslyBound != state) return null;
        boolean newlyBound = previouslyBound == null;
        if (!listenerAccess.fabrolia$bindAsyncIslandPlayerState(state)) return null;
        if (state.listenerGate != null && state.listenerGate != listener) {
            if (newlyBound) listenerAccess.fabrolia$unbindAsyncIslandPlayerState(state);
            return null;
        }
        state.listenerGate = listener;
        if (state.mainExecutionLeases != 0) return null;
        if (state.netherReservation != null) return null;
        // Leave deduplication of an already-handed-off entity ordinal to markMainFallback.
        if (handoffOwnsCurrentEntityOrdinalLocked(state)) return null;

        IslandPlayerTurnSession.View view = state.session.view();
        // Reattach an island-safe suffix left at the head of mainIngress; all other cuts block attach.
        boolean resumeIslandPrefix = canResumeIslandPrefixLocked(state, listener, player, view);
        if (hasOwnerAdmissionCutLocked(state) && !resumeIslandPrefix) return null;

        IslandPlayerTurnSession.OwnerStamp current = view.owner();
        long lifecycle = ((PlayerTickPhaseStamp) player).fabrolia$playerLifecycleEpoch();
        if (current != null && ownerFieldsMatch(current, player, listener, island,
                domain, lifecycle, kind)) {
            publishListing(state, island);
            state.eligible = true;
            return current;
        }

        long sessionEpoch = allocateSessionEpoch(state, current);
        IslandPlayerTurnSession.OwnerStamp next = new IslandPlayerTurnSession.OwnerStamp(
                player, listener, island, island.id, island.gen, domain,
                lifecycle, sessionEpoch, kind);
        boolean installed;
        if (current == null) {
            installed = state.session.attach(next);
        } else {
            var transfer = state.session.beginTransfer(current);
            installed = transfer.isPresent() && state.session.completeTransfer(
                    transfer.get(), next, IslandPlayerTurnSession.PacketDisposition.CARRY);
            if (!installed && transfer.isPresent()) {
                state.session.abortTransfer(transfer.get());
            }
        }
        if (!installed) {
            if (newlyBound) listenerAccess.fabrolia$unbindAsyncIslandPlayerState(state);
            return null;
        }
        if (current == null) {
            state.lifecycleInvalidated = false;
            state.auditedLifecycleMutationPending = false;
            state.hardLifecycleExitPending = false;
            state.deathLateLifecycleEpoch = -1L;
        }
        publishListing(state, island);
        state.eligible = true;
        if (resumeIslandPrefix) moveIslandPrefixToOwnerLocked(state, listener, next);
        return next;
    }

    /** Caller holds state; only a quiescent exact MAIN listener may resume this suffix. */
    private static boolean canResumeIslandPrefixLocked(
            PlayerState state, ServerGamePacketListenerImpl listener,
            ServerPlayer player, IslandPlayerTurnSession.View view) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException("A5 island-prefix admission without state lock");
        }
        return mayTakeIngressTaskLocked(state, listener)
                && islandPrefixHeadMayResumeLocked(state, listener, player, view);
    }

    /** True if no drain is active and any queued ingress decision task can be disarmed on attach. */
    static boolean mayTakeIngressTaskLocked(PlayerState state, ServerGamePacketListenerImpl listener) {
        MainIngressTask task = state.queuedIngressTask;
        return state.listenerGate == listener && state.mainExecutionLeases == 0
                && state.lifecycleMutationBodyDepth == 0 && state.netherReservation == null
                && (!state.mainIngressScheduled || task != null && task.listener == listener);
    }

    /** Shared by drain release (which still holds {@code mainIngressScheduled}) and island attach. */
    private static boolean islandPrefixHeadMayResumeLocked(
            PlayerState state, ServerGamePacketListenerImpl listener,
            ServerPlayer player, IslandPlayerTurnSession.View view) {
        return islandOnlyIngressLocked(state, listener, player, view) && islandVenueAvailable(player);
    }

    static boolean islandOnlyIngressLocked(PlayerState state, ServerGamePacketListenerImpl listener,
                                            ServerPlayer player, IslandPlayerTurnSession.View view) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException("A5 island-prefix decision without state lock");
        }
        if (view.phase() != IslandPlayerTurnSession.Phase.MAIN
                || view.owner() != null
                || state.mainIngressHandlerActive
                || state.mainEntityFallbackPending
                || state.mainDisconnectPending
                || state.trackingTopologyGap != null
                || state.lifecycleInvalidated
                || state.fallbackEntityAfterHandoff
                || state.causalRoutedCutoff != 0L
                || state.owedMainEntityOrdinals != 0 || state.routedIngressCount != 0
                || listener.player != player
                || state.mainIngress.isEmpty()) {
            return false;
        }
        // Resume only when the entire retained queue is island-safe so the body cannot pass a Main packet.
        for (InboundPacket inbound : state.mainIngress) {
            if (inbound.listener != listener || requiresMainIngress(state, inbound)) return false;
        }
        return true;
    }

    /** Moves the complete island-safe retained FIFO into the newly attached owner. */
    private static void moveIslandPrefixToOwnerLocked(
            PlayerState state, ServerGamePacketListenerImpl listener,
            IslandPlayerTurnSession.OwnerStamp owner) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException("A5 island-prefix transfer without state lock");
        }
        // Disarmed under the lock that MainIngressTask.run takes: an old queued copy then does nothing.
        state.queuedIngressTask = null;
        state.mainIngressScheduled = false;
        while (true) {
            InboundPacket inbound = state.mainIngress.peekFirst();
            if (inbound == null) return;
            if (requiresMainIngress(state, inbound)) {
                throw new IllegalStateException("A5 island-prefix transfer crossed a Main boundary");
            }
            if (inbound.listener != listener) {
                throw new IllegalStateException("A5 island-prefix transfer crossed listener identity");
            }
            if (state.session.enqueuePacket(owner, inbound).isEmpty()) {
                throw new IllegalStateException("A5 island-prefix transfer lost its attached owner");
            }
            if (state.mainIngress.pollFirst() != inbound) {
                throw new IllegalStateException("A5 island-prefix FIFO changed under state lock");
            }
        }
    }

    private static long allocateSessionEpoch(PlayerState state,
                                             IslandPlayerTurnSession.OwnerStamp current) {
        while (true) {
            long observed = state.nextSessionEpoch.get();
            if (observed < 0L || observed == Long.MAX_VALUE
                    || current != null && current.sessionEpoch() == Long.MAX_VALUE) {
                throw new IllegalStateException("A5 player session epoch exhausted");
            }
            long minimum = current == null ? observed
                    : Math.max(observed, current.sessionEpoch() + 1L);
            if (minimum == Long.MAX_VALUE) {
                throw new IllegalStateException("A5 player session epoch exhausted");
            }
            if (state.nextSessionEpoch.compareAndSet(observed, minimum + 1L)) return minimum;
        }
    }

    private static void publishListing(PlayerState state, IslandRegistry.PIsland island) {
        IslandRegistry.PIsland old = state.listedIsland;
        if (old == island) return;
        if (old != null) old.playerStates.remove(state);
        island.playerStates.add(state);
        state.listedIsland = island;
    }

    private static boolean ownerFieldsMatch(IslandPlayerTurnSession.OwnerStamp owner,
                                            ServerPlayer player,
                                            ServerGamePacketListenerImpl listener,
                                            IslandRegistry.PIsland island,
                                            EpochDomain domain,
                                            long lifecycle,
                                            IslandPlayerTurnSession.PlayerKind kind) {
        return owner.playerIdentity() == player
                && owner.listenerIdentity() == listener
                && owner.islandIdentity() == island
                && owner.islandId() == island.id
                && owner.islandGeneration() == island.gen
                && owner.domainIdentity() == domain
                && owner.lifecycleEpoch() == lifecycle
                && owner.kind() == kind;
    }

    private static boolean stillCurrent(IslandPlayerTurnSession.OwnerStamp owner,
                                        ServerPlayer player, RegionizedServer rs,
                                        IslandRegistry.PIsland island, EpochDomain domain) {
        return stillCurrent(owner, player, rs, island, domain, false);
    }

    private static boolean stillCurrent(IslandPlayerTurnSession.OwnerStamp owner,
                                        ServerPlayer player, RegionizedServer rs,
                                        IslandRegistry.PIsland island, EpochDomain domain,
                                        boolean allowAuditedLifecycleEpochAdvance) {
        long currentLifecycle = ((PlayerTickPhaseStamp) player).fabrolia$playerLifecycleEpoch();
        if (!lifecycleEpochMatchesPendingAuthority(
                currentLifecycle, owner.lifecycleEpoch(), allowAuditedLifecycleEpochAdvance)) {
            return false;
        }
        long lifecycle = allowAuditedLifecycleEpochAdvance ? owner.lifecycleEpoch() : currentLifecycle;
        return rs != null && enabledForAsync(rs) && rs.level == player.level()
                && !island.retired && ownerFieldsMatch(owner, player, player.connection,
                island, domain, lifecycle, classifyPlayer(player))
                && ownerLiveWithoutRoster(owner, player, allowAuditedLifecycleEpochAdvance);
    }

    private static boolean ownerLiveWithoutRoster(
            IslandPlayerTurnSession.OwnerStamp owner, ServerPlayer player,
            boolean allowAuditedLifecycleEpochAdvance) {
        long currentLifecycle = ((PlayerTickPhaseStamp) player).fabrolia$playerLifecycleEpoch();
        if (!RegionalPlayerEntityTicksV2.enabled() || owner.playerIdentity() != player
                || owner.listenerIdentity() != player.connection
                || player.connection == null || player.connection.player != player
                || player.level() != ((IslandRegistry.PIsland) owner.islandIdentity()).domainLevel()
                || ((IslandRegistry.PIsland) owner.islandIdentity()).retired
                || owner.domainIdentity() != ((IslandRegistry.PIsland) owner.islandIdentity()).domain
                || !lifecycleEpochMatchesPendingAuthority(
                currentLifecycle, owner.lifecycleEpoch(), allowAuditedLifecycleEpochAdvance)
                || (player.isRemoved() && (!allowAuditedLifecycleEpochAdvance
                || player.getRemovalReason() != null))
                || player.isChangingDimension()) {
            return false;
        }
        return isCarpetFake(player)
                || (player.connection.hasClientLoaded() && !player.hasDisconnected());
    }

    /** Generic topology keeps exact epoch; an audited live mutation must advance it. */
    static boolean lifecycleEpochMatchesPendingAuthority(
            long currentLifecycle, long ownerLifecycle,
            boolean allowAuditedLifecycleEpochAdvance) {
        return allowAuditedLifecycleEpochAdvance
                ? currentLifecycle > ownerLifecycle
                : currentLifecycle == ownerLifecycle;
    }

    /** Diagnostic only: names the first failing {@link #eligible} condition (never decides anything). */
    private static String ineligibleCause(ServerPlayer player, ServerLevel level,
                                          IslandPlayerTurnSession.PlayerKind kind) {
        if (level.tickRateManager().isFrozen()) return "server frozen";
        if (player.level() != level) return "level changed";
        if (player.isRemoved()) return "removed";
        if (player.isChangingDimension()) return "changing dimension";
        if (player.getVehicle() != null) return "riding";
        if (!player.getPassengers().isEmpty()) return "has passengers";
        if (player.getCamera() != player) return "spectating camera";
        PortalProcessor portalProcess = player.portalProcess;
        if (portalProcess != null && !(portalProcess.portal instanceof NetherPortalBlock)) {
            return "non-nether portal";
        }
        if (player.connection == null || player.connection.player != player) return "listener detached";
        if (!PlayerTickKnownModEnvelope.idleForAsync(player, kind)) return "mod envelope busy";
        if (player instanceof ParallelProcessor.TickGuard guard && guard.fabrolia$isPortalPending()) {
            return "portal pending";
        }
        if (PlayerRemoteState.leavesIslandVenue(player)) return "state in another island";
        if (kind != IslandPlayerTurnSession.PlayerKind.CARPET
                && (!player.connection.hasClientLoaded() || player.hasDisconnected())) {
            return "client not loaded";
        }
        return "unknown";
    }

    private static String earlyAdmissionFallbackCause(
            RegionizedServer rs, Region region, IslandRegistry.PIsland island,
            IslandPlayerTurnSession.PlayerKind kind, ServerPlayer player,
            ServerLevel level, long currentChunk) {
        if (!enabledForAsync(rs)) return "async player ticks off";
        if (island == null || island.retired || region.domain != island.domain) return "no live island";
        if (kind == null) return "unsupported player class";
        if (region.state() != RegionState.ACTIVE) return "region inactive";
        if (!rs.regionMatches(region, player.chunkPosition())
                || rs.islandOwnerOfChunk(currentChunk) != island) {
            return "chunk owned elsewhere";
        }
        return ineligibleCause(player, level, kind);
    }

    private static boolean eligible(ServerPlayer player, ServerLevel level,
                                    IslandPlayerTurnSession.PlayerKind kind) {
        PortalProcessor portalProcess = player.portalProcess;
        // Frozen ticks run on Main (islands skip bodies while frozen).
        if (level.tickRateManager().isFrozen()
                || player.level() != level || player.isRemoved() || player.isChangingDimension()
                || player.getVehicle() != null || !player.getPassengers().isEmpty()
                || player.getCamera() != player
                || (portalProcess != null && !(portalProcess.portal instanceof NetherPortalBlock))
                || player.connection == null || player.connection.player != player
                || !PlayerTickKnownModEnvelope.idleForAsync(player, kind)) {
            return false;
        }
        if (player instanceof ParallelProcessor.TickGuard guard && guard.fabrolia$isPortalPending()) {
            return false;
        }
        // Remote open menu or block break (e.g. after same-level teleport) runs on Main under the global fence.
        if (PlayerRemoteState.leavesIslandVenue(player)) return false;
        return kind == IslandPlayerTurnSession.PlayerKind.CARPET
                || (player.connection.hasClientLoaded() && !player.hasDisconnected());
    }

    /** Quiescent-Main snapshot for deciding whether an island-safe FIFO head may resume on an island. */
    private static boolean islandVenueAvailable(ServerPlayer player) {
        if (player == null || !(player.level() instanceof ServerLevel level)) return false;
        RegionizedServer runtime = RegionScheduler.forLevel(level);
        IslandPlayerTurnSession.PlayerKind kind = classifyPlayer(player);
        if (kind == null || !enabledForAsync(runtime) || !eligible(player, level, kind)) return false;
        long chunk = player.chunkPosition().pack();
        IslandRegistry.PIsland island = runtime.islandOwnerOfChunk(chunk);
        Region region = runtime.regionizer().peekRegionForChunk(chunk);
        return island != null && !island.retired && island.domain != null
                && island.domain.owner == island && region != null
                && region.state() == RegionState.ACTIVE
                && region.domain == island.domain
                && runtime.regionMatches(region, player.chunkPosition());
    }

    /** Internal routed mutations and audited Main packets may never resume on an island. */
    private static boolean requiresMainIngress(PlayerState state, InboundPacket inbound) {
        return inbound == null || isMainEntityOrdinal(inbound) || inbound.listenerTick != null
                || inbound == state.mainInteractionPacket || inbound.isRoutedMutation()
                || hasInvalidBlockAckSequence(inbound.packet)
                || AsyncIslandPacketPolicy.usesMainFifo(inbound.packet);
    }

    /**
     * Main's global entity pass: returns true when the player's tick was already served or must wait
     * behind an earlier queued listener/E ordinal instead of running inline.
     */
    public static boolean deferGlobalPassPlayerTick(ServerPlayer player) {
        if (!(player instanceof AsyncIslandPlayerAccess) || !enabledForAsync()) return false;
        ServerGamePacketListenerImpl listener = player.connection;
        if (listener == null || listener.player != player) return false;
        PlayerState state = state(player);
        synchronized (state) {
            if (!state.mainDisconnectPending && (sourceServedCurrentOrdinalLocked(state)
                    || handoffOwnsCurrentEntityOrdinalLocked(state)
                    || mainHasEntityBodyOfTickLocked(state, MainClock.tick()))) return true;
            if (nothingPrecedesMainBodyLocked(state)) return false;
        }
        return markMainFallback(player, true, "global pass before handoff");
    }

    /**
     * Frozen-level variant of {@link #deferGlobalPassPlayerTick}: game time stands still while frozen,
     * so running-tick markers belong to the last running tick and are cleared to avoid swallowing this body.
     */
    static boolean deferFrozenPassPlayerTick(ServerPlayer player) {
        if (!(player instanceof AsyncIslandPlayerAccess) || !enabledForAsync()) return false;
        ServerGamePacketListenerImpl listener = player.connection;
        if (listener == null || listener.player != player) return false;
        PlayerState state = state(player);
        synchronized (state) {
            state.owedHandoffEntityL = Long.MIN_VALUE;
            state.handoffSourceL = Long.MIN_VALUE;
            state.handoffSourceMainL = Long.MIN_VALUE;
            if (nothingPrecedesMainBodyLocked(state)) return false;
        }
        return markMainFallback(player, true, "frozen pass before handoff");
    }

    /** State lock: Main owns the player and no earlier body or listener tick is still queued. */
    private static boolean nothingPrecedesMainBodyLocked(PlayerState state) {
        IslandPlayerTurnSession.View view = state.session.view();
        return view.owner() == null && !isMainHandoffPhase(view.phase())
                && !state.mainDisconnectPending && !state.mainIngressHandlerActive
                && state.owedMainEntityOrdinals == 0
                && (state.mainIngress.isEmpty() || !listenerTickQueuedLocked(state));
    }

    /** State lock: records a connection-tick listener skip left to the player's island for tick T. */
    private static void noteConnSkipLocked(PlayerState state, ServerGamePacketListenerImpl listener,
                                           Runnable body, IslandPlayerTurnSession.Phase phase) {
        long t = MainClock.tick();
        if (t == Long.MIN_VALUE || !OrderIds.islandsOnMainClock()) return;
        if (state.connSkippedL != Long.MIN_VALUE && state.connSkippedL != t) {
            lateSkipLocked(state, venueIslandOf(listener.player), "overwrite");
        }
        state.connSkippedL = t;
        state.connSkippedBody = body;
        state.connSkippedListener = listener;
    }

    /** {@link IslandClock#contextTime()} outside an island unit. */
    private static final long NO_UNIT_TICK = -1L;

    /** Current island unit tick if inside a unit, otherwise Main's tick. */
    static long unitOrMainTick() {
        long l = IslandClock.contextTime();
        return l != NO_UNIT_TICK ? l : MainClock.tick();
    }

    /** True while a lifecycle-owed handoff owns the current Main/unit tick's entity ordinal. */
    private static boolean handoffOwnsCurrentEntityOrdinalLocked(PlayerState state) {
        long t = state.owedHandoffEntityL;
        if (t == Long.MIN_VALUE) return false;
        long main = MainClock.tick();
        if (main > t) state.owedHandoffEntityL = Long.MIN_VALUE;
        return t == main && t == unitOrMainTick();
    }

    /** Caller holds state. Crossing to Main did not erase the source's already-served E. */
    private static boolean sourceServedCurrentOrdinalLocked(PlayerState state) {
        long main = state.handoffSourceMainL;
        if (main == Long.MIN_VALUE) return false;
        long t = MainClock.tick();
        if (t > main) {
            state.handoffSourceL = Long.MIN_VALUE;
            state.handoffSourceMainL = Long.MIN_VALUE;
        }
        return main == t && state.handoffSourceL == unitOrMainTick();
    }

    /** Paths that queue a Main entity body and append its listener tick. */
    static final int APPEND_OWED_HANDOFF = 0;
    static final int APPEND_DETACHED_FALLBACK = 1;
    static final int APPEND_IN_HANDOFF = 2;
    static final int APPEND_HANDOFF_PUBLICATION = 3;
    static final int APPEND_DEFERRED_FALLBACK = 4;
    static final int APPEND_FALLBACK_MARKER = 5;
    static final AtomicLongArray APPENDS_BY_PATH = new AtomicLongArray(6);

    static String appendsByPath() {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < APPENDS_BY_PATH.length(); i++) {
            if (i > 0) b.append('/');
            b.append(APPENDS_BY_PATH.get(i));
        }
        return b.toString();
    }

    private static void appendSkippedListenerLocked(PlayerState state, ServerGamePacketListenerImpl listener,
                                                    int path) {
        appendSkippedListenerLocked(state, listener, path, unitOrMainTick());
    }

    /** State lock: queues any skipped/kept listener tick of {@code l} right behind the E body just queued. */
    private static void appendSkippedListenerLocked(PlayerState state, ServerGamePacketListenerImpl listener,
                                                    int path, long l) {
        if (takeIslandListenerLocked(state, listener, l)) {
            APPENDS_BY_PATH.incrementAndGet(path);
            enqueueMainIngressLocked(state, listener, InboundPacket.listenerTick(listener, state.islandListenerBody));
            if (isMainHandoffPhase(state.session.view().phase())) state.handoffQueuedL = l;
            ISLAND_LISTENERS_QUEUED.increment();
            if (ClockTrace.ENABLED) ClockTrace.listener(listener.player, "islandQueued L=" + l, "-");
            return;
        }
        if (state.lateSkips != null && !state.lateSkips.isEmpty()) {
            long s = l;
            for (Iterator<LateSkip> it = state.lateSkips.iterator(); it.hasNext(); ) {
                LateSkip m = it.next();
                if (m.l() != s || m.listener() != listener || m.body() == null) continue;
                it.remove();
                SKIP_LATE_OPEN.decrement();
                APPENDS_BY_PATH.incrementAndGet(path);
                enqueueMainIngressLocked(state, listener, InboundPacket.listenerTick(listener, m.body()));
                if (isMainHandoffPhase(state.session.view().phase())) state.handoffQueuedL = s;
                SKIP_LATE_RECOVERED.increment();
                long main = MainClock.tick();
                if (main != Long.MIN_VALUE) SKIP_LATE_MAX_TICKS.accumulateAndGet(main - s, Math::max);
                if (ClockTrace.ENABLED) ClockTrace.listener(listener.player, "skipLateRecovered L=" + s, "-");
                break;
            }
        }
        if (state.connSkippedL == Long.MIN_VALUE) return;
        if (l != state.connSkippedL || state.connSkippedListener != listener || state.connSkippedBody == null) {
            return;
        }
        Runnable body = state.connSkippedBody;
        clearConnSkipLocked(state);
        APPENDS_BY_PATH.incrementAndGet(path);
        enqueueMainIngressLocked(state, listener, InboundPacket.listenerTick(listener, body));
        if (isMainHandoffPhase(state.session.view().phase()) || state.pendingRealLate != null) {
            state.handoffQueuedL = l;
        }
        SKIP_RECOVERED.increment();
        if (ClockTrace.ENABLED) ClockTrace.listener(listener.player, "skipRecovered L=" + l, "-");
    }

    /** Listener ticks Main ran because an island cut the turn after Main's connection tick. */
    static final LongAdder ISLAND_LISTENERS_QUEUED = new LongAdder();
    /** Entity bodies of cut turns that the player's new vehicle had already ticked. */
    static final LongAdder CUT_TURNS_TICKED_BY_VEHICLE = new LongAdder();

    /** State lock: records that the player's island owns this connection tick's listener tick. */
    private static void noteIslandListenerLocked(PlayerState state, ServerGamePacketListenerImpl listener,
                                                 Runnable body) {
        long t = MainClock.tick();
        if (t == Long.MIN_VALUE || !OrderIds.islandsOnMainClock() || state.lastIslandTurnL == t) return;
        if (state.islandListener != listener) state.islandListeners.clear();
        state.islandListeners.add(t);
        state.islandListenerBody = body;
        state.islandListener = listener;
    }

    private static boolean takeIslandListenerLocked(PlayerState state, ServerGamePacketListenerImpl listener, long l) {
        return state.islandListener == listener && state.islandListeners.remove(l);
    }

    private static void lateSkipLocked(PlayerState state, IslandRegistry.PIsland venue, String cause) {
        if (state.connSkippedL == Long.MIN_VALUE) return;
        switch (cause) {
            case "timeout" -> SKIP_LATE_TIMEOUT.increment();
            case "unitEnded" -> SKIP_LATE_UNIT_ENDED.increment();
            case "sweep" -> SKIP_LATE_SWEEP.increment();
            default -> SKIP_LATE_OVERWRITE.increment();
        }
        if (state.lateSkips == null) state.lateSkips = new ArrayDeque<>(2);
        state.lateSkips.add(new LateSkip(state.connSkippedL, state.connSkippedBody, state.connSkippedListener,
                venue, cause));
        SKIP_LATE_OPEN.increment();
    }

    /**
     * Resolves armed {@code lateSkips} whose island unit finished: recover behind Main's entity body,
     * or drop as {@link #SKIP_LOST} rather than running the listener tick alone without knowing whether E ran.
     */
    private static void lateSkipResolveAtLanding(PlayerState state) {
        if (state.lateSkips == null || state.lateSkips.isEmpty()) return;
        long main = MainClock.tick();
        for (Iterator<LateSkip> it = state.lateSkips.iterator(); it.hasNext(); ) {
            LateSkip m = it.next();
            IslandRegistry.PIsland venue = m.venue();
            if (venue != null && venue.retired && m.listener() != null) {
                // Follow merges/splits to the current venue island.
                IslandRegistry.PIsland now = venueIslandOf(m.listener().player);
                if (now != null) venue = now;
            }
            boolean ended = venue == null || venue.retired || venue.logicalTick >= m.l()
                    || main != Long.MIN_VALUE && main - m.l() > LATE_SKIP_MAX_TICKS;
            if (!ended) continue;
            it.remove();
            SKIP_LATE_OPEN.decrement();
            if (state.lastIslandTurnL == m.l()) {
                SKIP_LATE_ISLAND_RAN.increment();
                continue;
            }
            if (queueListenerBehindMainBodyLocked(state, m.listener(), m.body(), m.l())) {
                SKIP_LATE_RECOVERED.increment();
                continue;
            }
            SKIP_LOST.increment();
            noteSkipLossLocked(state, m, venue, main);
        }
    }

    private static boolean queueListenerBehindMainBodyLocked(PlayerState state,
            ServerGamePacketListenerImpl listener, Runnable body, long l) {
        if (!state.mainBodies.contains(l) || state.mainListeners.contains(l) || body == null || listener == null
                || state.listenerGate != null && state.listenerGate != listener || state.mainDisconnectPending
                || state.session.view().phase() != IslandPlayerTurnSession.Phase.MAIN) return false;
        enqueueMainIngressLocked(state, listener, InboundPacket.listenerTick(listener, body));
        return true;
    }

    private static final long LATE_SKIP_MAX_TICKS = 200L;

    private static void clearConnSkipLocked(PlayerState state) {
        state.connSkippedL = Long.MIN_VALUE;
        state.connSkippedBody = null;
        state.connSkippedListener = null;
    }

    private static void noteSkipLossLocked(PlayerState state, LateSkip m, IslandRegistry.PIsland venue,
                                           long main) {
        MainHandoffContinuation closer = state.publishedCloser;
        lastSkipLoss = "t:" + m.l() + ";cause:" + m.cause() + ";main:" + main
                + ";now:" + state.session.view().phase()
                + ";lastTurnL:" + state.lastIslandTurnL
                + ";owedE:" + state.owedMainEntityOrdinals
                + ";lastEL:" + state.lastEntityOrdinalL
                + ";fbAfter:" + state.fallbackEntityAfterHandoff
                + ";cutL:" + state.cutTurnL
                + ";closer:" + (closer == null ? "none" : closer.executionStateName())
                + ";venue:" + (venue == null ? "none" : venue.id + "@" + venue.logicalTick
                + (venue.retired ? "R" : ""));
    }

    /**
     * Returns true when the ordinal was already served, an ordered ISLAND->MAIN handoff owns it,
     * or an authenticated disconnect cancels it before entry.
     */
    private static boolean markMainFallback(ServerPlayer player, boolean scheduleEntityTick, String cause) {
        MAIN_FALLBACKS.increment();
        MainFallbackStats.FALLBACKS.increment(cause);
        if (!(player instanceof AsyncIslandPlayerAccess) || !enabledForAsync()) return false;
        PlayerState state = state(player);
        ServerGamePacketListenerImpl listener = player.connection;
        if (listener == null || listener.player != player) return false;
        PlayerState bound = bindListenerState(listener);
        if (bound != null) state = bound;
        synchronized (state) {
            IslandPlayerTurnSession.View view = state.session.view();
            if (scheduleEntityTick && handoffOwnsCurrentEntityOrdinalLocked(state)
                    && !state.mainDisconnectPending
                    && view.phase() != IslandPlayerTurnSession.Phase.DISCONNECTED) {
                HANDOFF_OWED_DEDUPES.increment();
                return true;
            }
            if (view.phase() == IslandPlayerTurnSession.Phase.DISCONNECTED) {
                if (consumeExactTerminalPreBodyOrdinalLocked(state, player, listener)) return true;
                state.eligible = false;
                throw new IllegalStateException(
                        "A5 entity ordinal reached an unauthenticated terminal session");
            }
            if (state.mainDisconnectPending) {
                state.eligible = false;
                if (isExactPendingPreBodyDisconnectLocked(state, player, listener, view)) return true;
                throw new IllegalStateException(
                        "A5 entity ordinal overlapped an unauthenticated pending player disconnect");
            }
            if (sourceServedCurrentOrdinalLocked(state)) return true;
            if (view.owner() == null) {
                state.eligible = false;
                if (!scheduleEntityTick) return false;
                if (view.phase() != IslandPlayerTurnSession.Phase.MAIN) {
                    throw new IllegalStateException(
                            "A5 detached Main fallback observed phase " + view.phase());
                }
                if (state.listenerGate != null && state.listenerGate != listener) {
                    throw new IllegalStateException("A5 detached Main fallback crossed listener identity");
                }
                state.listenerGate = listener;
                enqueueMainIngressLocked(state, listener, newMainEntityOrdinalLocked(state, listener, player));
                appendSkippedListenerLocked(state, listener, APPEND_DETACHED_FALLBACK);
                if (!state.mainIngressScheduled
                        && !(state.netherReservation != null
                        && state.netherReservation.player == player
                        && state.netherReservation.listener == listener
                        && state.mainIngress.peekFirst() == state.netherReservation.marker)) {
                    throw new IllegalStateException(
                            "A5 Main listener chain could not carry its owed entity body");
                }
                return true;
            }

            // While a handoff closer is pending, the old prefix will be prepended ahead of this E marker.
            if (isMainHandoffPhase(view.phase())) {
                if (state.cutTurn != null && state.cutTurn.player() == player
                        && state.cutTurn.l() == unitOrMainTick()) return true;
                enqueueMainIngressLocked(state, listener, newMainEntityOrdinalLocked(state, listener, player));
                appendSkippedListenerLocked(state, listener, APPEND_IN_HANDOFF);
                return true;
            }

            // Lifecycle cut while source still owes late close: suppress source ordinal, queue new destination ones.
            if (state.lifecycleInvalidated && (view.phase() == IslandPlayerTurnSession.Phase.EARLY_DONE
                    || view.phase() == IslandPlayerTurnSession.Phase.LATE_RUNNING)) {
                PendingLate pending = state.pendingRealLate;
                if (pending == null || pending.listener != listener
                        || !view.owner().matchesExactly(pending.owner)
                        || !state.session.isAwaitingRealLate(pending.permit)
                        && !state.session.isRunningRealLate(pending.permit)) {
                    throw new IllegalStateException("A5 destination ordinal lost the source late slot");
                }
                if (OrderIds.islandsOnMainClock() && pending.mainL == MainClock.tick()
                        && pending.unitL == unitOrMainTick()) {
                    if (DEBUG_LATE_TRANSFER_LOG) {
                        LOGGER.warn("[softcutlate] {} skipped the entity ordinal of {} before "
                                        + "its old island closed the turn ({})",
                                Thread.currentThread().getName(), player.getScoreboardName(), cause);
                    }
                    return true;
                }
                if (!pending.sourceListenerSelected) queueTransferredLateLocked(pending);
                enqueueMainIngressLocked(state, listener, newMainEntityOrdinalLocked(state, listener, player));
                appendSkippedListenerLocked(state, listener, APPEND_IN_HANDOFF);
                return true;
            }

            // An entered island body is never retried on Main.
            if (isActiveIslandTurnPhase(view.phase())) {
                throw new IllegalStateException(
                        "A5 entity ordinal overlapped another island body"
                                + overlapDetailLocked(state, player, view));
            }

            // Publish E before preparing the closer so packet admission closes at this exact ordinal edge.
            enqueueMainIngressLocked(state, listener, newMainEntityOrdinalLocked(state, listener, player));
            appendSkippedListenerLocked(state, listener, APPEND_HANDOFF_PUBLICATION);
            if (netherOwnsQuarantinedSuffixLocked(state, player)) return true;
            if (scheduleMainHandoffLocked(state, player, false)) {
                MainFallbackStats.HANDOFFS.increment(cause);
                return true;
            }
            state.eligible = false;
            throw new IllegalStateException(
                    "A5 owed entity ordinal could not enter its ordered Main handoff");
        }
    }

    private static String overlapDetailLocked(PlayerState state, ServerPlayer player,
                                              IslandPlayerTurnSession.View view) {
        IslandPlayerTurnSession.OwnerStamp owner = view.owner();
        Object ownerIsland = owner == null ? null : owner.islandIdentity();
        EpochDomain visiting = Thread.currentThread() instanceof RegionWorkerThread worker
                ? worker.currentDomain : null;
        long chunk = player.chunkPosition().pack();
        RegionizedServer runtime = player.level() instanceof ServerLevel level
                ? RegionScheduler.forLevel(level) : null;
        IslandRegistry.PIsland chunkOwner = runtime == null ? null : runtime.islandOwnerOfChunk(chunk);
        return " (player=" + player.getScoreboardName() + " phase=" + view.phase()
                + " owner=" + islandName(ownerIsland instanceof IslandRegistry.PIsland p ? p : null)
                + " sessionEpoch=" + (owner == null ? -1L : owner.sessionEpoch())
                + " visiting=" + (visiting == null ? Thread.currentThread().getName()
                        : islandName(visiting.owner))
                + " chunk=" + ChunkPos.getX(chunk) + "," + ChunkPos.getZ(chunk)
                + " chunkOwner=" + islandName(chunkOwner)
                + " invalidated=" + state.lifecycleInvalidated
                + " audited=" + state.auditedLifecycleMutationPending
                + " gapReceipt=" + (state.trackingTopologyGap != null) + ")";
    }

    private static String islandName(IslandRegistry.PIsland island) {
        return island == null ? "-" : "island#" + island.id + "/gen" + island.gen;
    }

    /** Allocate one exact ordinal marker while the listener-state monitor is held. */
    private static InboundPacket newMainEntityOrdinalLocked(
            PlayerState state, ServerGamePacketListenerImpl listener, ServerPlayer player) {
        return newMainEntityOrdinalLocked(state, listener, player, unitOrMainTick());
    }

    private static InboundPacket newMainEntityOrdinalLocked(
            PlayerState state, ServerGamePacketListenerImpl listener, ServerPlayer player, long l) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException("A5 Main entity ordinal allocation without state lock");
        }
        if (state.owedMainEntityOrdinals >= MAX_OWED_MAIN_ENTITY_ORDINALS) {
            throw new IllegalStateException(
                    "A5 owed Main entity ordinal FIFO exceeded " + MAX_OWED_MAIN_ENTITY_ORDINALS + " entries");
        }
        long ordinal = state.nextMainEntityOrdinal;
        if (ordinal <= 0L || ordinal == Long.MAX_VALUE) {
            throw new IllegalStateException("A5 Main entity ordinal sequence exhausted");
        }
        state.nextMainEntityOrdinal = ordinal + 1L;
        state.lastEntityOrdinalL = l;
        return InboundPacket.entityOrdinal(listener, player, ordinal);
    }

    /**
     * State lock: queues the entity body Main owes after a handoff (using a cut turn's tick if present) and its
     * listener tick.
     */
    private static void enqueueOwedBodyLocked(PlayerState state, ServerGamePacketListenerImpl listener,
                                              ServerPlayer player, int path) {
        CutTurn cut = state.cutTurn;
        state.cutTurn = null;
        long l = cut == null ? unitOrMainTick() : cut.l();
        InboundPacket ordinal = newMainEntityOrdinalLocked(state, listener, player, l);
        if (cut != null && cut.player() == player) {
            state.cutTurnOrdinal = ordinal;
            state.cutTurnTickCount = cut.tickCount();
        }
        enqueueMainIngressLocked(state, listener, ordinal);
        appendSkippedListenerLocked(state, listener, path, l);
    }

    private static boolean isMainEntityOrdinal(InboundPacket inbound) {
        return inbound != null && inbound.entityOrdinal();
    }

    private static ServerPlayer fallbackPlayer(InboundPacket inbound) {
        if (!isMainEntityOrdinal(inbound) || inbound.fallbackPlayer() == null) {
            throw new IllegalStateException("A5 Main entity marker lost its player");
        }
        return inbound.fallbackPlayer();
    }

    private static void accountMainEntityOrdinalAppendLocked(PlayerState state, InboundPacket inbound) {
        if (!isMainEntityOrdinal(inbound)) return;
        if (state.owedMainEntityOrdinals >= MAX_OWED_MAIN_ENTITY_ORDINALS) {
            throw new IllegalStateException("A5 owed Main entity ordinal accounting overflow");
        }
        state.owedMainEntityOrdinals++;
    }

    private static void accountMainEntityOrdinalCompletionLocked(PlayerState state, InboundPacket inbound) {
        if (!isMainEntityOrdinal(inbound) || state.owedMainEntityOrdinals <= 0) {
            throw new IllegalStateException("A5 owed Main entity ordinal accounting underflow");
        }
        state.owedMainEntityOrdinals--;
    }

    private static boolean isActiveMainEntityOrdinalLocked(PlayerState state, InboundPacket inbound) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException("A5 active Main entity ordinal read without state lock");
        }
        return state.mainEntityFallbackPending
                && state.activeMainEntityFallback == inbound
                && state.mainIngress.peekFirst() == inbound;
    }

    private static void convertDeferredFallbackToMarkerLocked(
            PlayerState state, ServerGamePacketListenerImpl listener) {
        if (!Thread.holdsLock(state) || !state.fallbackEntityAfterHandoff) return;
        ServerPlayer current = listener.player;
        if (current == null) {
            throw new IllegalStateException("A5 deferred entity fallback lost its listener player");
        }
        state.fallbackEntityAfterHandoff = false;
        enqueueOwedBodyLocked(state, listener, current, APPEND_DEFERRED_FALLBACK);
    }

    private static void verifyMainEntityOrdinalAccountingLocked(PlayerState state) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException("A5 Main entity ordinal audit without state lock");
        }
        int observed = 0;
        for (InboundPacket inbound : state.mainIngress) {
            if (isMainEntityOrdinal(inbound)) observed++;
        }
        if (observed != state.owedMainEntityOrdinals) {
            throw new IllegalStateException(
                    "A5 Main entity ordinal ledger diverged: queue=" + observed
                            + ", owed=" + state.owedMainEntityOrdinals);
        }
        if (state.mainEntityFallbackPending != (state.activeMainEntityFallback != null)) {
            throw new IllegalStateException("A5 Main entity ordinal active marker diverged");
        }
        if (state.activeMainEntityFallback != null
                && state.mainIngress.peekFirst() != state.activeMainEntityFallback) {
            throw new IllegalStateException("A5 active Main entity ordinal left the FIFO head");
        }
        if (state.mainEntityFallbackAdmitted && !state.mainEntityFallbackPending) {
            throw new IllegalStateException("A5 admitted Main entity ordinal lost its active marker");
        }
    }

    private static void completeMainEntityOrdinalLocked(PlayerState state, InboundPacket inbound) {
        if (!isActiveMainEntityOrdinalLocked(state, inbound)) {
            throw new IllegalStateException("A5 Main entity ordinal completion lost its FIFO head");
        }
        if (state.mainIngress.pollFirst() != inbound) {
            throw new IllegalStateException("A5 Main entity ordinal FIFO changed under state lock");
        }
        accountMainEntityOrdinalCompletionLocked(state, inbound);
        state.mainEntityFallbackAdmitted = false;
        state.mainEntityFallbackPending = false;
        state.activeMainEntityFallback = null;
    }

    private static boolean scheduleMainHandoffLocked(
            PlayerState state, ServerPlayer player, boolean scheduleEntityTick) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException("A5 Main handoff publication without state lock");
        }
        RegionScheduler.throwWorkerFailureIfAny();
        IslandPlayerTurnSession.View view = state.session.view();
        if (isMainHandoffPhase(view.phase())) {
            if (scheduleEntityTick) state.fallbackEntityAfterHandoff = true;
            return true;
        }
        IslandPlayerTurnSession.OwnerStamp owner = view.owner();
        if (owner == null || owner.playerIdentity() != player) return false;
        Optional<IslandPlayerTurnSession.MainHandoff<InboundPacket>> prepared =
                state.session.prepareMainHandoff(owner);
        if (prepared.isEmpty()) return false;
        return publishPreparedMainHandoffLocked(state, player, prepared.get(), scheduleEntityTick);
    }

    private static boolean schedulePacketPrefixMainHandoffLocked(
            PlayerState state, ServerPlayer player,
            IslandPlayerTurnSession.EarlyPermit<InboundPacket> permit) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException("A5 packet-prefix handoff publication without state lock");
        }
        RegionScheduler.throwWorkerFailureIfAny();
        if (state.mainDisconnectPending
                || !explicitLifecycleMutationPending(state) && state.mainInteractionPacket == null) {
            return false;
        }
        Optional<IslandPlayerTurnSession.MainHandoff<InboundPacket>> prepared =
                state.session.preparePacketPrefixMainHandoff(permit);
        if (prepared.isEmpty()) return false;
        state.fallbackEntityAfterHandoff = true;
        state.publishedCloser = null;
        boolean published = publishPreparedMainHandoffLocked(state, player, prepared.get(), true);
        long l = IslandClock.contextTime();
        if (published && l != NO_UNIT_TICK) state.cutTurn = new CutTurn(l, player, player.tickCount);
        if (published && l != NO_UNIT_TICK && state.publishedCloser != null) {
            state.cutTurnCloser = state.publishedCloser;
            state.cutTurnL = l;
        } else if (published && l != NO_UNIT_TICK) {
            CUT_TURN_UNRECORDED.increment();
        }
        return published;
    }

    private static boolean publishPreparedMainHandoffLocked(
            PlayerState state, ServerPlayer player,
            IslandPlayerTurnSession.MainHandoff<InboundPacket> handoff,
            boolean scheduleEntityTick) {
        return publishPreparedMainHandoffLocked(state, player, handoff, scheduleEntityTick, null);
    }

    /** {@code afterAccept} runs in the same healthy cut after the MAIN_HANDOFF CAS and before closer entry. */
    private static boolean publishPreparedMainHandoffLocked(
            PlayerState state, ServerPlayer player,
            IslandPlayerTurnSession.MainHandoff<InboundPacket> handoff,
            boolean scheduleEntityTick, Runnable afterAccept) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException("A5 prepared Main handoff publication without state lock");
        }
        MainHandoffContinuation closer = null;
        try {
            var server = ParallelProcessor.getServer();
            if (server == null) throw new IllegalStateException("A5 handoff lost its server");
            Object sourceIdentity = handoff.oldOwner().islandIdentity();
            if (!(sourceIdentity instanceof IslandRegistry.PIsland source)) {
                throw new IllegalStateException("A5 Main handoff lost its source island identity");
            }
            validateMainHandoffSource(handoff.oldOwner(), source);
            if (ClockTrace.ENABLED) ClockTrace.handoffPublished(player, state, scheduleEntityTick);
            closer = new MainHandoffContinuation(server, source, state, player, handoff, scheduleEntityTick);
            if (state.lifecycleMutationBodyDepth != 0) {
                if (state.pendingLifecycleHandoff != null) {
                    throw new IllegalStateException(
                            "A5 lifecycle body retained two Main handoff continuations");
                }
                MainHandoffContinuation staged = closer;
                RegionScheduler.commitSuccessIfHealthy(() -> {
                    acceptPreparedMainHandoffLocked(state, handoff);
                    if (afterAccept != null) afterAccept.run();
                    state.pendingLifecycleHandoff = staged;
                });
                return true;
            }
            closer.publishOnce(afterAccept);
            state.publishedCloser = closer;
            return true;
        } catch (Throwable publicationFailure) {
            Throwable failure = publishFatalFailure(publicationFailure);
            if (closer == null) {
                try {
                    failure = abortUnfinishedMainHandoff(state, handoff, failure);
                } catch (Throwable cleanup) {
                    failure = FailStops.mergeFailure(failure, cleanup);
                }
            } else {
                failure = cancelAndAbortMainHandoff(closer, failure);
            }
            throw AsyncIslandPlayerTicks.<RuntimeException>rethrowAs(publishFatalFailure(failure));
        }
    }

    /** Fixed, allocation-free session CAS used only from a scheduler healthy cut. */
    private static void acceptPreparedMainHandoffLocked(
            PlayerState state, IslandPlayerTurnSession.MainHandoff<InboundPacket> handoff) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException("A5 Main handoff acceptance without PlayerState lock");
        }
        if (!state.session.acceptMainHandoff(handoff)) {
            throw new IllegalStateException("A5 prepared Main handoff lost its exact source frame");
        }
    }

    /**
     * OFFERING/ACCEPTED receipt for a terminal player handoff: queued before the healthy cut, enters
     * only after {@code acceptPublication} publishes ACCEPTED, or exits without a body if cancelled.
     */
    private static final class TurnHandoffReceipt implements Runnable {
        private final MinecraftServer server;
        private final PlayerState state;
        private final ServerPlayer player;
        private volatile int executionState;
        private Thread publisherThread;
        private volatile boolean inlineAttempt;

        private static final int NEW = 0;
        private static final int OFFERING = 1;
        private static final int ACCEPTED = 2;
        private static final int RUNNING = 3;
        private static final int TERMINAL = 4;
        private static final int CANCELLED = 5;

        private TurnHandoffReceipt(MinecraftServer server, PlayerState state, ServerPlayer player) {
            this.server = Objects.requireNonNull(server, "server");
            this.state = Objects.requireNonNull(state, "state");
            this.player = Objects.requireNonNull(player, "player");
        }

        private synchronized void preparePublication() {
            if (executionState != NEW) {
                throw new IllegalStateException("A5 terminal handoff receipt offered more than once");
            }
            publisherThread = Thread.currentThread();
            executionState = OFFERING;
            try {
                server.schedule(new TickTask(server.getTickCount(), this));
            } catch (Throwable publicationFailure) {
                // Keep OFFERING until the caller installs W and cancels via cancelPublication.
                throw AsyncIslandPlayerTicks.<RuntimeException>rethrowAs(publicationFailure);
            }
            if (executionState != OFFERING) {
                throw new IllegalStateException("A5 terminal handoff ran before receipt acceptance");
            }
        }

        private synchronized void acceptPublication() {
            if (executionState != OFFERING) {
                throw new IllegalStateException("A5 terminal handoff lost its OFFERING receipt");
            }
            executionState = ACCEPTED;
        }

        private synchronized Throwable cancelPublication(Throwable primary) {
            if (executionState == NEW || executionState == OFFERING) {
                executionState = CANCELLED;
                return primary;
            }
            if (executionState == CANCELLED || executionState == TERMINAL) return primary;
            return FailStops.mergeFailure(primary, new IllegalStateException(
                    "A5 terminal handoff cancellation crossed accepted body entry"));
        }

        private void runInlineIfNeeded() {
            if (inlineAttempt) run();
        }

        @Override
        public void run() {
            if (executionState == OFFERING && Thread.currentThread() == publisherThread) {
                inlineAttempt = true;
                return;
            }
            while (executionState == OFFERING) Thread.onSpinWait();

            Throwable failure = null;
            synchronized (this) {
                if (executionState == CANCELLED) {
                    executionState = TERMINAL;
                    return;
                }
                if (executionState != ACCEPTED) {
                    failure = publishFatalFailure(new IllegalStateException(
                            "A5 terminal handoff receipt executed more than once"));
                    executionState = TERMINAL;
                } else {
                    executionState = RUNNING;
                }
            }

            if (failure == null) {
                try {
                    RegionScheduler.runSuccessBodyIfHealthy(() ->
                            schedulePendingMainIngressHandoff(state, player));
                } catch (Throwable thrown) {
                    failure = publishFatalFailure(thrown);
                }
            }
            synchronized (this) {
                executionState = TERMINAL;
            }
            if (failure == null) {
                try {
                    // Linearize normal task return against a peer W after mandatory TERMINAL cleanup.
                    RegionScheduler.commitSuccessIfHealthy(() -> {});
                } catch (Throwable peerFailure) {
                    failure = publishFatalFailure(peerFailure);
                }
            }
            if (failure != null) FailStops.rethrow(publishFatalFailure(failure));
        }
    }

    /** Single physical-Main batch publishing all staged closers of a lifecycle scope. */
    private static final class LifecycleHandoffBatch implements Runnable {
        private final MinecraftServer server;
        private final List<LifecycleBodyToken> tokens;
        private final int markedBodyCount;
        private final int readyCount;
        private volatile int executionState;
        private Throwable cancellationFailure;
        private Thread publisherThread;
        private volatile boolean inlineAttempt;
        private boolean landedEarly;

        private static final int NEW = 0;
        private static final int PUBLISHING = 1;
        private static final int PUBLISHED = 2;
        private static final int RUNNING = 3;
        private static final int TERMINAL = 4;
        private static final int CANCELLED = 5;

        private LifecycleHandoffBatch(MinecraftServer server, List<LifecycleBodyToken> tokens,
                                      int markedBodyCount, int readyCount) {
            this.server = Objects.requireNonNull(server, "server");
            this.tokens = Objects.requireNonNull(tokens, "tokens");
            this.markedBodyCount = markedBodyCount;
            this.readyCount = readyCount;
        }

        private void publishOnce() {
            preparePublication();
            try {
                RegionScheduler.commitSuccessIfHealthy(this::acceptPublication);
            } catch (Throwable publicationFailure) {
                Throwable winner = publishFatalFailure(publicationFailure);
                winner = cancelAndAbortAll(winner);
                throw AsyncIslandPlayerTicks.<RuntimeException>rethrowAs(winner);
            }
            if (inlineAttempt) run();
        }

        private synchronized void preparePublication() {
            if (executionState != NEW) {
                throw new IllegalStateException("A5 lifecycle handoff batch published more than once");
            }
            publisherThread = Thread.currentThread();
            executionState = PUBLISHING;
            try {
                server.schedule(new TickTask(server.getTickCount(), this::runFromQueue));
            } catch (Throwable publicationFailure) {
                Throwable winner = publishFatalFailure(publicationFailure);
                if (executionState == PUBLISHING) {
                    cancellationFailure = winner;
                    executionState = CANCELLED;
                }
                throw AsyncIslandPlayerTicks.<RuntimeException>rethrowAs(winner);
            }
            if (executionState != PUBLISHING) {
                throw new IllegalStateException(
                        "A5 lifecycle handoff batch ran before publication acceptance");
            }
        }

        private synchronized void acceptPublication() {
            if (executionState != PUBLISHING) {
                throw new IllegalStateException("A5 lifecycle handoff batch lost its publication receipt");
            }
            executionState = PUBLISHED;
        }

        private void runFromQueue() {
            if (landedEarly) return;
            run();
        }

        private boolean landEarly() {
            if (landedEarly || executionState != PUBLISHED) return false;
            landedEarly = true;
            run();
            return true;
        }

        private boolean owesCurrentTick() {
            long t = MainClock.tick();
            if (t == Long.MIN_VALUE) return false;
            for (int index = 0; index < markedBodyCount; index++) {
                MainHandoffContinuation closer = tokens.get(index).completedHandoff;
                if (closer == null) continue;
                synchronized (closer.state) {
                    if (closer.state.owedHandoffEntityL == t || closer.state.owedHandoffListenerL == t) return true;
                }
            }
            return false;
        }

        @Override
        public void run() {
            if (executionState == PUBLISHING && Thread.currentThread() == publisherThread) {
                inlineAttempt = true;
                return;
            }
            while (executionState == PUBLISHING) Thread.onSpinWait();
            Throwable failure = null;
            synchronized (this) {
                if (executionState == CANCELLED) {
                    failure = cancellationFailure;
                    if (failure == null) {
                        failure = new IllegalStateException(
                                "A5 cancelled lifecycle handoff batch lost its exact failure");
                    }
                    failure = publishFatalFailure(failure);
                } else if (executionState != PUBLISHED) {
                    failure = publishFatalFailure(new IllegalStateException(
                            "A5 lifecycle handoff batch executed more than once"));
                } else {
                    executionState = RUNNING;
                }
                try {
                    if (failure == null) {
                        RegionScheduler.throwWorkerFailureIfAny();
                        if (!server.isSameThread()) {
                            throw new IllegalStateException(
                                    "A5 lifecycle handoff batch ran off physical Main");
                        }
                        int executed = 0;
                        for (int index = 0; index < markedBodyCount; index++) {
                            LifecycleBodyToken token = tokens.get(index);
                            MainHandoffContinuation closer = token.completedHandoff;
                            if (closer == null) continue;
                            // Keep token rollback-capable until closer wins entry against W.
                            RegionScheduler.runSuccessBodyIfHealthy(() -> {
                                closer.admitLifecycleBatchExecution();
                                token.completedHandoff = null;
                                closer.run();
                            });
                            RegionScheduler.throwWorkerFailureIfAny();
                            executed++;
                        }
                        if (executed != readyCount) {
                            throw new IllegalStateException(
                                    "A5 lifecycle handoff batch lost a staged continuation");
                        }
                    }
                } catch (Throwable thrown) {
                    failure = publishFatalFailure(thrown);
                } finally {
                    failure = cancelAndAbortAllLocked(failure);
                    executionState = TERMINAL;
                }
            }
            if (failure == null) {
                try {
                    RegionScheduler.commitSuccessIfHealthy(() -> {});
                } catch (Throwable peerFailure) {
                    failure = publishFatalFailure(peerFailure);
                }
            }
            if (failure != null) {
                throw AsyncIslandPlayerTicks.<RuntimeException>rethrowAs(publishFatalFailure(failure));
            }
        }

        private synchronized Throwable cancelAndAbortAll(Throwable primary) {
            if (executionState == NEW || executionState == PUBLISHING || executionState == PUBLISHED) {
                cancellationFailure = primary;
                executionState = CANCELLED;
            }
            return cancelAndAbortAllLocked(primary);
        }

        private Throwable cancelAndAbortAllLocked(Throwable primary) {
            return cancelStagedLifecycleHandoffs(tokens, markedBodyCount, primary);
        }
    }

    /** Single physical-Main continuation closing one quiescent island-to-Main handoff. */
    private static final class MainHandoffContinuation implements Runnable {
        private final MinecraftServer server;
        private final IslandRegistry.PIsland source;
        private final PlayerState state;
        private final ServerPlayer player;
        private final IslandPlayerTurnSession.MainHandoff<InboundPacket> handoff;
        private final boolean scheduleEntityTick;
        private volatile int executionState;
        private Throwable cancellationFailure;
        private Thread publisherThread;
        private volatile boolean inlineAttempt;
        private volatile boolean landedEarly;

        private static final int NEW = 0;
        private static final int OFFERING = 1;
        private static final int ACCEPTED = 2;
        private static final int RUNNING = 3;
        private static final int TERMINAL = 4;
        private static final int CANCELLED = 5;

        private String executionStateName() {
            String name = switch (executionState) {
                case NEW -> "NEW";
                case OFFERING -> "OFFERING";
                case ACCEPTED -> "ACCEPTED";
                case RUNNING -> "RUNNING";
                case TERMINAL -> "TERMINAL";
                case CANCELLED -> "CANCELLED";
                default -> String.valueOf(executionState);
            };
            return landedEarly ? name + "/early" : name;
        }

        private MainHandoffContinuation(
                MinecraftServer server, IslandRegistry.PIsland source,
                PlayerState state, ServerPlayer player,
                IslandPlayerTurnSession.MainHandoff<InboundPacket> handoff,
                boolean scheduleEntityTick) {
            this.server = server;
            this.source = source;
            this.state = state;
            this.player = player;
            this.handoff = handoff;
            this.scheduleEntityTick = scheduleEntityTick;
        }

        private synchronized void admitLifecycleBatchExecution() {
            if (executionState != NEW) {
                throw new IllegalStateException(
                        "A5 lifecycle handoff continuation lost its staged state");
            }
            executionState = ACCEPTED;
        }

        /** Offers once, then commits session acceptance, {@code afterAccept}, and ACCEPTED in one cut. */
        private void publishOnce(Runnable afterAccept) {
            synchronized (this) {
                if (executionState != NEW) {
                    throw new IllegalStateException(
                            "A5 Main handoff continuation published more than once");
                }
                publisherThread = Thread.currentThread();
                executionState = OFFERING;
                server.schedule(new TickTask(server.getTickCount(), this));
                if (inlineAttempt) {
                    throw new IllegalStateException(
                            "A5 Main handoff queue executed inline before acceptance");
                }
                if (executionState != OFFERING) {
                    throw new IllegalStateException("A5 Main handoff ran before receipt acceptance");
                }
            }
            RegionScheduler.commitSuccessIfHealthy(() -> acceptPublication(afterAccept));
        }

        private synchronized void acceptPublication(Runnable afterAccept) {
            if (executionState != OFFERING) {
                throw new IllegalStateException("A5 Main handoff lost its OFFERING receipt");
            }
            acceptPreparedMainHandoffLocked(state, handoff);
            if (afterAccept != null) afterAccept.run();
            executionState = ACCEPTED;
        }

        /**
         * Physical Main outside {@code state}: runs accepted continuation early, waiting up to {@code boundNanos} if
         * OFFERING.
         */
        private boolean landEarly(long boundNanos) {
            long start = System.nanoTime();
            while (executionState == OFFERING) {
                if (System.nanoTime() - start > boundNanos) return false;
                Thread.onSpinWait();
            }
            if (landedEarly || executionState != ACCEPTED) return false;
            landedEarly = true;
            if (runOnce(false)) return true;
            // A lifecycle body is active: leave the queued task to run it.
            landedEarly = false;
            return false;
        }

        @Override
        public void run() {
            if (landedEarly) return;
            runOnce(true);
        }

        /**
         * Defers close while a lifecycle body of this player is active, sharing the {@code state} lock cut
         * with {@code begin/finishLifecycleMutationBody} so either this reads depth 0 or the depth-0 edge
         * finds {@code parkedCloser}. Parks only when {@code fromQueue} (early landing leaves the queued task).
         */
        private boolean waitsForLifecycleBody(boolean fromQueue) {
            synchronized (state) {
                if (state.lifecycleMutationBodyDepth == 0) return false;
                if (fromQueue) {
                    if (state.parkedCloser != null && state.parkedCloser != this) {
                        throw new IllegalStateException(
                                "A5 a second Main handoff continuation parked behind one lifecycle body");
                    }
                    state.parkedCloser = this;
                }
            }
            HANDOFF_BODY_WAITS.increment();
            return true;
        }

        private void requeueAfterLifecycleBody() {
            server.schedule(new TickTask(server.getTickCount(), this));
        }

        /** Returns false if a lifecycle body is active and the continuation deferred without starting. */
        private boolean runOnce(boolean fromQueue) {
            if (executionState == OFFERING && Thread.currentThread() == publisherThread) {
                inlineAttempt = true;
                return true;
            }
            while (executionState == OFFERING) Thread.onSpinWait();
            Throwable failure = null;
            synchronized (this) {
                if (executionState == CANCELLED) {
                    failure = cancellationFailure;
                    if (failure == null) {
                        failure = new IllegalStateException(
                                "A5 cancelled Main handoff lost its exact failure");
                    }
                    failure = publishFatalFailure(failure);
                } else if (executionState != ACCEPTED) {
                    failure = publishFatalFailure(new IllegalStateException(
                            "A5 Main handoff continuation executed more than once"));
                } else if (server.isSameThread() && waitsForLifecycleBody(fromQueue)) {
                    return false;
                } else {
                    executionState = RUNNING;
                }
                try {
                    if (failure == null) {
                        RegionScheduler.throwWorkerFailureIfAny();
                        if (!server.isSameThread()) {
                            throw new IllegalStateException(
                                    "A5 Main handoff continuation ran off physical Main");
                        }
                        if (Thread.holdsLock(state)) {
                            throw new IllegalStateException(
                                    "A5 Main handoff continuation executed inline under state lock");
                        }
                        validateMainHandoffSource(handoff.oldOwner(), source);
                        RegionScheduler.runSuccessBodyIfHealthy(() ->
                                finishMainHandoff(state, player, handoff, scheduleEntityTick));
                        if (ClockTrace.ENABLED) ClockTrace.handoffDone(player);
                    }
                } catch (Throwable thrown) {
                    failure = publishFatalFailure(thrown);
                } finally {
                    try {
                        failure = containMainHandoffFailure(state, handoff, failure);
                    } catch (Throwable cleanup) {
                        failure = FailStops.mergeFailure(failure, cleanup);
                    }
                    executionState = TERMINAL;
                }
            }
            synchronized (state) {
                if (state.publishedCloser == this) state.publishedCloser = null;
            }
            if (failure == null) {
                try {
                    RegionScheduler.commitSuccessIfHealthy(() -> {});
                } catch (Throwable peerFailure) {
                    failure = publishFatalFailure(peerFailure);
                }
            }
            if (failure != null) {
                throw AsyncIslandPlayerTicks.<RuntimeException>rethrowAs(publishFatalFailure(failure));
            }
            return true;
        }

        private synchronized void cancelBeforePublication(Throwable primary) {
            if (executionState == NEW || executionState == OFFERING || executionState == ACCEPTED) {
                cancellationFailure = primary;
                executionState = CANCELLED;
                return;
            }
            if (executionState != CANCELLED && executionState != TERMINAL) {
                throw new IllegalStateException("A5 Main handoff cancellation crossed its active body");
            }
        }
    }

    private static Throwable cancelStagedLifecycleHandoffs(
            List<LifecycleBodyToken> tokens, int markedBodyCount, Throwable primary) {
        Throwable failure = primary;
        for (int index = markedBodyCount - 1; index >= 0; index--) {
            try {
                LifecycleBodyToken token = tokens.get(index);
                MainHandoffContinuation closer = token.completedHandoff;
                token.completedHandoff = null;
                if (closer != null) failure = cancelAndAbortMainHandoff(closer, failure);
            } catch (Throwable cleanup) {
                failure = FailStops.mergeFailure(failure, cleanup);
            }
        }
        return failure;
    }

    private static Throwable cancelAndAbortMainHandoff(
            MainHandoffContinuation closer, Throwable primary) {
        Throwable failure = primary;
        try {
            closer.cancelBeforePublication(failure);
        } catch (Throwable cleanup) {
            failure = FailStops.mergeFailure(failure, cleanup);
        }
        try {
            failure = abortUnfinishedMainHandoff(closer.state, closer.handoff, failure);
        } catch (Throwable cleanup) {
            failure = FailStops.mergeFailure(failure, cleanup);
        }
        return failure;
    }

    private static void validateMainHandoffSource(
            IslandPlayerTurnSession.OwnerStamp owner, IslandRegistry.PIsland source) {
        if (owner.islandIdentity() != source
                || owner.islandId() != source.id
                || owner.islandGeneration() != source.gen
                || owner.domainIdentity() != source.domain) {
            throw new IllegalStateException(
                    "A5 Main handoff crossed its captured source island generation/domain");
        }
    }

    private static Throwable containMainHandoffFailure(
            PlayerState state, IslandPlayerTurnSession.MainHandoff<InboundPacket> handoff,
            Throwable failure) {
        if (failure == null) return null;
        return abortUnfinishedMainHandoff(state, handoff, failure);
    }

    /** Allocation-free exact rollback used only on a terminal failure path. */
    private static Throwable abortUnfinishedMainHandoff(
            PlayerState state, IslandPlayerTurnSession.MainHandoff<InboundPacket> handoff,
            Throwable failure) {
        synchronized (state) {
            if (state.session.abortMainHandoff(handoff)) {
                state.eligible = false;
                state.lifecycleInvalidated = true;
                return failure;
            }
            IslandPlayerTurnSession.Phase phase = state.session.phase();
            if (phase == IslandPlayerTurnSession.Phase.MAIN_HANDOFF) {
                return FailStops.mergeFailure(failure, new IllegalStateException(
                        "A5 rejected Main-handoff continuation stranded its current claim"));
            }
            if (phase == IslandPlayerTurnSession.Phase.MAIN_DRAINING) {
                return FailStops.mergeFailure(failure, new IllegalStateException(
                        "A5 Main-handoff failure stranded its detached FIFO before MAIN"));
            }
            // MAIN/DISCONNECTED or an already rolled-back stale claim belongs to another edge; do not poison it.
            return failure;
        }
    }

    /**
     * Append to the listener boundary queue. While an island or closer owns the session,
     * the queue is the admission cut; in quiescent MAIN only a Main-required head arms drain.
     */
    private static void enqueueMainIngressLocked(PlayerState state, ServerGamePacketListenerImpl listener,
                                                 InboundPacket inbound) {
        if (!Thread.holdsLock(state)) throw new IllegalStateException("A5 Main ingress publication without state lock");
        if (state.listenerGate != null && state.listenerGate != listener) {
            throw new IllegalStateException("A5 Main ingress crossed listener identity");
        }
        if (isMainEntityOrdinal(inbound)) {
            if (inbound.listener() != listener || fallbackPlayer(inbound).connection != listener) {
                throw new IllegalStateException("A5 Main entity ordinal crossed listener/player identity");
            }
            if (state.owedMainEntityOrdinals >= MAX_OWED_MAIN_ENTITY_ORDINALS) {
                throw new IllegalStateException(
                        "A5 owed Main entity ordinal FIFO exceeded " + MAX_OWED_MAIN_ENTITY_ORDINALS + " entries");
            }
        }
        state.listenerGate = listener;
        state.mainIngress.addLast(inbound);
        accountMainEntityOrdinalAppendLocked(state, inbound);
        armMainIngressIfRequiredLocked(state, listener);
    }

    private static void prependMainIngressLocked(PlayerState state, ServerGamePacketListenerImpl listener,
                                                 List<IslandPlayerTurnSession.PacketEnvelope<InboundPacket>> suffix) {
        if (!Thread.holdsLock(state)) throw new IllegalStateException("A5 Main ingress prepend without state lock");
        if (state.listenerGate != null && state.listenerGate != listener) {
            throw new IllegalStateException("A5 Main ingress suffix crossed listener identity");
        }
        state.listenerGate = listener;
        for (IslandPlayerTurnSession.PacketEnvelope<InboundPacket> envelope : suffix) {
            InboundPacket inbound = envelope.packet();
            if (isMainEntityOrdinal(inbound) || inbound.listenerTick != null
                    || inbound.listener != listener || inbound.isRoutedMutation()) {
                throw new IllegalStateException("A5 Main ingress suffix has stale/internal listener work");
            }
        }
        for (int index = suffix.size() - 1; index >= 0; index--) {
            InboundPacket inbound = suffix.get(index).packet();
            state.mainIngress.addFirst(inbound);
        }
        // Still MAIN_DRAINING; closer publishes MAIN before making one scheduling decision.
    }

    /** True only while a routed mutation covered by the active causal cutoff exists. */
    private static boolean hasCausalRoutedCandidateLocked(PlayerState state) {
        if (!Thread.holdsLock(state)) throw new IllegalStateException("A5 causal ingress decision without state lock");
        if (state.causalRoutedCutoff == 0L) return false;
        if (noRoutedOrSoleRoutedAtTailLocked(state)) {
            InboundPacket sole = state.routedIngressCount == 1 ? state.mainIngress.peekLast() : null;
            if (sole != null && sole.routedSequence() <= state.causalRoutedCutoff) return true;
            state.causalRoutedCutoff = 0L;
            return false;
        }
        for (InboundPacket candidate : state.mainIngress) {
            if (state.netherReservation != null && candidate == state.netherReservation.marker) return false;
            if (candidate.isRoutedMutation() && candidate.routedSequence() <= state.causalRoutedCutoff) return true;
        }
        state.causalRoutedCutoff = 0L;
        return false;
    }

    /**
     * O(1) fast path for causal-cutoff scans when no routed mutation exists or the sole one is at tail
     * (e.g. a handler's own continuation behind a large packet backlog). Disabled while a Nether marker sits in queue.
     */
    private static boolean noRoutedOrSoleRoutedAtTailLocked(PlayerState state) {
        if (state.netherReservation != null) return false;
        if (state.routedIngressCount == 0) return true;
        if (state.routedIngressCount != 1) return false;
        InboundPacket last = state.mainIngress.peekLast();
        return last != null && last.isRoutedMutation();
    }

    /** Caller holds state and the session has already published quiescent MAIN. */
    private static boolean shouldRunMainIngressHeadLocked(PlayerState state, ServerGamePacketListenerImpl listener) {
        if (!Thread.holdsLock(state)) throw new IllegalStateException("A5 Main ingress route without state lock");
        if (state.netherReservation != null && state.mainIngress.peekFirst() == state.netherReservation.marker) {
            return false;
        }
        InboundPacket head = state.mainIngress.peekFirst();
        if (head == null) return false;
        if (hasCausalRoutedCandidateLocked(state) || requiresMainIngress(state, head)) return true;
        ServerPlayer player = listener.player;
        return !islandPrefixHeadMayResumeLocked(state, listener, player, state.session.view());
    }

    /**
     * Main inspects the live venue before arming; a Netty thread schedules one Main decision
     * task without reading player state, which returns any island-safe suffix to the next attach.
     */
    private static void armMainIngressIfRequiredLocked(PlayerState state, ServerGamePacketListenerImpl listener) {
        if (!Thread.holdsLock(state)) throw new IllegalStateException("A5 Main ingress arm without state lock");
        if (state.netherReservation != null && state.mainIngress.peekFirst() == state.netherReservation.marker) return;
        if (state.mainIngressScheduled || state.mainIngress.isEmpty()
                || state.session.view().phase() != IslandPlayerTurnSession.Phase.MAIN
                || RegionalPlayerEntityTicksV2.isPhysicalServerThread(ParallelProcessor.getServer())
                && !shouldRunMainIngressHeadLocked(state, listener)) {
            return;
        }
        state.mainIngressScheduled = true;
        scheduleMainIngressTaskLocked(state, listener);
    }

    private static void scheduleMainIngressTaskLocked(PlayerState state, ServerGamePacketListenerImpl listener) {
        if (!Thread.holdsLock(state) || !state.mainIngressScheduled) {
            throw new IllegalStateException("A5 Main ingress schedule without ownership");
        }
        try {
            var server = ParallelProcessor.getServer();
            if (server == null) throw new IllegalStateException("A5 Main ingress lost its server");
            MainIngressTask task = new MainIngressTask(state, listener);
            state.queuedIngressTask = task;
            server.schedule(new TickTask(server.getTickCount(), task));
        } catch (Throwable publicationFailure) {
            // Reopen admission marker on rejected schedule so no listener chain wedges closed.
            Throwable failure = publishFatalFailure(publicationFailure);
            try {
                state.mainIngressScheduled = false;
                state.queuedIngressTask = null;
            } catch (Throwable cleanup) {
                failure = publishFatalFailure(FailStops.mergeFailure(failure, cleanup));
            }
            FailStops.rethrow(publishFatalFailure(failure));
        }
    }

    /**
     * Synchronous receipt for the tagged task installed at vanilla's {@code MinecraftServer.execute}.
     * Checks identity presence (not head position); a pending disconnect cannot clear it.
     */
    static boolean ownsQueuedMainCommand(PlayerState expectedState, ServerGamePacketListenerImpl listener,
                                         Packet<?> packet) {
        if (expectedState == null || listener == null || packet == null) return false;
        int ownership;
        synchronized (expectedState) {
            ownership = queuedMainCommandOwnershipLocked(expectedState, listener, packet);
        }
        if (ownership < 0) {
            failExactMainCommand("A5 retained Main command marker crossed its exact listener state");
            return false;
        }
        return ownership > 0;
    }

    /** 0 absent, 1 retained marker, -1 corrupt. */
    private static int queuedMainCommandOwnershipLocked(PlayerState state, ServerGamePacketListenerImpl listener,
                                                        Packet<?> packet) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException("A5 queued Main command ownership read without state lock");
        }
        if (!AsyncIslandPacketContinuations.isMainCommandPacket(packet)) return 0;

        int matches = 0;
        boolean exactEnvelope = false;
        for (InboundPacket inbound : state.mainIngress) {
            if (inbound.packet() != packet) continue;
            matches++;
            exactEnvelope = !inbound.entityOrdinal() && !inbound.isRoutedMutation() && inbound.listener() == listener;
        }
        if (matches == 0) return 0;
        if (matches != 1 || !exactEnvelope
                || !(listener instanceof AsyncIslandListenerAccess access)
                || access.fabrolia$asyncIslandPlayerState() != state
                || state.listenerGate != listener) {
            return -1;
        }
        return 1;
    }

    /** 0 absent, 1 retained terminal marker, -1 duplicate/corrupt. */
    private static int terminalMainCommandOwnershipLocked(PlayerState state, ServerGamePacketListenerImpl listener,
                                                          Packet<?> packet) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException("A5 terminal Main command ownership read without state lock");
        }
        int matches = 0;
        for (Packet<?> retained : state.terminalMainCommands) {
            if (retained == packet) matches++;
        }
        if (matches == 0) return 0;
        if (matches != 1
                || !AsyncIslandPacketContinuations.isMainCommandPacket(packet)
                || state.listenerGate != listener
                || state.session.view().phase() != IslandPlayerTurnSession.Phase.DISCONNECTED
                || !(listener instanceof AsyncIslandListenerAccess access)
                || access.fabrolia$asyncIslandPlayerState() != state) {
            return -1;
        }
        return 1;
    }

    /**
     * Waits only behind an active E marker, Nether reservation marker, or older command marker
     * in the same FIFO; ordinary predecessors drain inline in this Main slot.
     */
    private static boolean exactMainCommandBlockedLocked(PlayerState state, ServerGamePacketListenerImpl listener,
                                                         Packet<?> packet) {
        if (!Thread.holdsLock(state) || queuedMainCommandOwnershipLocked(state, listener, packet) != 1) {
            throw new IllegalStateException("A5 exact Main command blocker read lost its retained marker");
        }
        verifyMainEntityOrdinalAccountingLocked(state);
        InboundPacket active = state.activeMainEntityFallback;
        if (active != null) {
            if (!isActiveMainEntityOrdinalLocked(state, active)) {
                throw new IllegalStateException("A5 exact Main command found a detached active E predecessor");
            }
            return true;
        }
        for (InboundPacket inbound : state.mainIngress) {
            if (state.netherReservation != null && inbound == state.netherReservation.marker) return true;
            if (inbound.packet() == packet) return false;
            if (AsyncIslandPacketContinuations.isMainCommandPacket(inbound.packet())) {
                if (inbound.entityOrdinal() || inbound.isRoutedMutation() || inbound.listener() != listener) {
                    throw new IllegalStateException("A5 exact Main command predecessor was structurally corrupt");
                }
                return true;
            }
        }
        throw new IllegalStateException("A5 exact Main command blocker scan missed its target marker");
    }

    /**
     * Wait for FIFO predecessors or an active body of this listener further up the stack;
     * rescheduled when that drain or Main lease ends.
     */
    private static boolean exactMainCommandMustWaitLocked(
            PlayerState state, ServerGamePacketListenerImpl listener,
            Packet<?> packet) {
        boolean blocked = exactMainCommandBlockedLocked(state, listener, packet);
        return blocked || ownListenerBodyBelowLocked(state, listener, packet);
    }

    /**
     * State lock: true if a managed block inside an active handler, command task, or direct
     * Main execution lease of this listener pumped this command task re-entrantly.
     */
    private static boolean ownListenerBodyBelowLocked(
            PlayerState state, ServerGamePacketListenerImpl listener, Packet<?> packet) {
        return state.mainIngressHandlerActive || state.mainExecutionLeases > 0
                || AsyncIslandPacketContinuations.exactMainCommandListenerTaskBelow(packet, listener);
    }

    /** State lock: parked solely behind a held Main lease (no active ingress handler), so lease end must resume it. */
    private static boolean parkBehindOwnMainLeaseLocked(PlayerState state) {
        if (state.mainExecutionLeases <= 0 || state.mainIngressHandlerActive) return false;
        state.mainIngressLeaseParked = true;
        OWN_LEASE_WAITS.increment();
        return true;
    }

    /**
     * Physical Main, inside {@link MainExecutionLease#finish} after the last lease ended with parked work:
     * reschedules a parked drain (returns null), or returns the listener so the caller schedules its first
     * deferred command outside the lock (including after a disconnect during the lease).
     */
    private static ServerGamePacketListenerImpl resumeAfterOwnMainLeaseLocked(PlayerState state) {
        if (!Thread.holdsLock(state)) throw new IllegalStateException("A5 lease resume without state lock");
        ServerGamePacketListenerImpl listener = state.listenerGate;
        if (listener == null) {
            throw new IllegalStateException("A5 Main work parked behind a lease lost its listener gate");
        }
        IslandPlayerTurnSession.Phase phase = state.session.view().phase();
        if (phase == IslandPlayerTurnSession.Phase.MAIN) {
            if (state.mainIngressHandlerActive) {
                throw new IllegalStateException("A5 Main ingress handler active when its listener's lease ended");
            }
            if (state.mainIngressScheduled && state.queuedIngressTask == null) {
                scheduleMainIngressTaskLocked(state, listener);
                return null;
            }
        } else if (phase != IslandPlayerTurnSession.Phase.DISCONNECTED) {
            // Only MAIN listener ticks pump tasks under a lease (holding MAIN against attach; only disconnect ends it).
            // ISLAND_READY tracking leases never pump the task queue, so any other phase is invalid.
            throw new IllegalStateException("A5 Main work parked behind a lease found phase " + phase);
        }
        return listener;
    }

    /** The original/deferred tagged TickTask itself is the retained drain owner. */
    private static void retainExactMainCommandDrainLocked(PlayerState state, ServerGamePacketListenerImpl listener) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException("A5 exact Main command drain claim without state lock");
        }
        if (state.mainIngressScheduled) return;
        if (state.listenerGate != listener || state.mainIngress.isEmpty()
                || state.session.view().phase() != IslandPlayerTurnSession.Phase.MAIN) {
            throw new IllegalStateException("A5 exact Main command could not retain its Main drain marker");
        }
        state.mainIngressScheduled = true;
    }

    /** The current tagged task may drain an older island-safe ordinary prefix on Main. */
    private static boolean exactMainCommandTargetRetainedLocked(
            PlayerState state, ServerGamePacketListenerImpl listener) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException("A5 exact Main command target scan without state lock");
        }
        for (InboundPacket inbound : state.mainIngress) {
            if (AsyncIslandPacketContinuations.exactMainCommandTaskActive(inbound.packet(), listener)) return true;
        }
        return false;
    }

    /** Publish only the first command marker's deferred baton so later commands never overtake earlier ones. */
    private static void scheduleFirstDeferredMainCommand(PlayerState state, ServerGamePacketListenerImpl listener) {
        Packet<?> deferred = null;
        synchronized (state) {
            if (state.listenerGate != listener) return;
            if (state.session.view().phase() == IslandPlayerTurnSession.Phase.DISCONNECTED) {
                Packet<?> first = state.terminalMainCommands.peekFirst();
                if (first != null && AsyncIslandPacketContinuations.deferredExactMainCommand(first, listener)) {
                    deferred = first;
                }
            } else {
                for (InboundPacket inbound : state.mainIngress) {
                    if (state.netherReservation != null && inbound == state.netherReservation.marker) break;
                    if (!AsyncIslandPacketContinuations.isMainCommandPacket(inbound.packet())) continue;
                    if (inbound.entityOrdinal() || inbound.isRoutedMutation() || inbound.listener() != listener) {
                        throw new IllegalStateException("A5 deferred Main command scan found a corrupt marker");
                    }
                    if (AsyncIslandPacketContinuations.deferredExactMainCommand(inbound.packet(), listener)) {
                        deferred = inbound.packet();
                        retainExactMainCommandDrainLocked(state, listener);
                    }
                    break;
                }
            }
        }
        if (deferred != null) AsyncIslandPacketContinuations.scheduleDeferredExactMainCommand(deferred, listener);
    }

    /** Consume or defer one command against the retained terminal FIFO. */
    private static void drainTerminalExactMainCommand(PlayerState state, ServerGamePacketListenerImpl listener,
                                                      Packet<?> packet) {
        synchronized (state) {
            if (terminalMainCommandOwnershipLocked(state, listener, packet) != 1) {
                failExactMainCommand("A5 terminal Main command lost its retained order receipt");
                return;
            }
            // Wait behind an older terminal command or an active body of this listener on the stack.
            boolean nested = ownListenerBodyBelowLocked(state, listener, packet);
            if (state.terminalMainCommands.peekFirst() != packet || nested) {
                if (nested) {
                    NESTED_COMMAND_DEFERRALS.increment();
                    parkBehindOwnMainLeaseLocked(state);
                }
                AsyncIslandPacketContinuations.deferExactMainCommandTask(packet, listener);
                return;
            }
            if (state.terminalMainCommands.pollFirst() != packet) {
                failExactMainCommand("A5 terminal Main command FIFO changed under state lock");
                return;
            }
        }
        runFailStopMainTask(() -> {
            handle(packet, listener);
            PACKETS_REPLAYED.increment();
        });
        AsyncIslandPacketContinuations.completeExactMainCommandTask(packet, listener);
        scheduleFirstDeferredMainCommand(state, listener);
    }

    /**
     * Body of the globally-queued command task: drains through the listener FIFO, or executes directly
     * from the terminal FIFO after disconnect. Any other absence is fail-stop.
     */
    static void drainExactMainCommand(PlayerState state, ServerGamePacketListenerImpl listener,
                                      Packet<?> packet, MinecraftServer server) {
        if (state == null || listener == null || packet == null || server == null
                || !RegionalPlayerEntityTicksV2.isPhysicalServerThread(server)
                || !AsyncIslandPacketContinuations.isMainCommandPacket(packet)
                || !AsyncIslandPacketContinuations.exactMainCommandTaskActive(packet, listener)) {
            failExactMainCommand("A5 exact Main command task escaped its physical-Main capability");
            return;
        }

        boolean queued;
        boolean terminallyRetained;
        boolean corrupt;
        boolean blocked;
        synchronized (state) {
            int ownership = queuedMainCommandOwnershipLocked(state, listener, packet);
            int terminalOwnership = ownership == 0
                    ? terminalMainCommandOwnershipLocked(state, listener, packet) : 0;
            queued = ownership > 0;
            terminallyRetained = terminalOwnership > 0;
            corrupt = ownership < 0 || terminalOwnership < 0;
            if (queued) retainExactMainCommandDrainLocked(state, listener);
            blocked = queued && exactMainCommandMustWaitLocked(state, listener, packet);
            if (queued && !blocked && state.mainExecutionLeases > 0) OWN_LEASE_COMMAND_TASKS.increment();
            // Unblocked task owns the drain; blocked command leaves older task to process its prefix.
            if (queued && !blocked) state.queuedIngressTask = null;
        }

        if (corrupt) {
            failExactMainCommand("A5 exact Main command task found a corrupt retained FIFO marker");
            return;
        }
        if (terminallyRetained) {
            drainTerminalExactMainCommand(state, listener, packet);
            return;
        }
        if (blocked) {
            synchronized (state) {
                if (queuedMainCommandOwnershipLocked(state, listener, packet) != 1
                        || !exactMainCommandMustWaitLocked(state, listener, packet)) {
                    failExactMainCommand("A5 exact Main command blocker changed before deferral");
                    return;
                }
                if (ownListenerBodyBelowLocked(state, listener, packet)) {
                    NESTED_COMMAND_DEFERRALS.increment();
                    parkBehindOwnMainLeaseLocked(state);
                }
                AsyncIslandPacketContinuations.deferExactMainCommandTask(packet, listener);
            }
            return;
        }
        if (queued) {
            drainMainIngress(state, listener);
            boolean markerRemains;
            boolean nowBlocked;
            boolean terminalRetained;
            synchronized (state) {
                int ownership = queuedMainCommandOwnershipLocked(state, listener, packet);
                int terminalOwnership = ownership == 0
                        ? terminalMainCommandOwnershipLocked(state, listener, packet) : 0;
                if (ownership < 0 || terminalOwnership < 0) {
                    failExactMainCommand("A5 exact Main command drain corrupted its FIFO marker");
                    return;
                }
                markerRemains = ownership > 0;
                nowBlocked = markerRemains && exactMainCommandMustWaitLocked(state, listener, packet);
                terminalRetained = terminalOwnership > 0;
            }
            if (markerRemains) {
                if (!nowBlocked) {
                    failExactMainCommand("A5 exact Main command task returned before consuming its marker");
                    return;
                }
                synchronized (state) {
                    if (queuedMainCommandOwnershipLocked(state, listener, packet) != 1
                            || !exactMainCommandMustWaitLocked(state, listener, packet)) {
                        failExactMainCommand("A5 exact Main command blocker changed before late deferral");
                        return;
                    }
                    if (ownListenerBodyBelowLocked(state, listener, packet)) {
                        NESTED_COMMAND_DEFERRALS.increment();
                        parkBehindOwnMainLeaseLocked(state);
                    }
                    AsyncIslandPacketContinuations.deferExactMainCommandTask(packet, listener);
                }
                return;
            }
            if (!AsyncIslandPacketContinuations.exactMainCommandBodyEntered(packet, listener)) {
                if (!terminalRetained) {
                    failExactMainCommand("A5 exact Main command marker disappeared before body entry");
                    return;
                }
                drainTerminalExactMainCommand(state, listener, packet);
                return;
            }
            AsyncIslandPacketContinuations.completeExactMainCommandTask(packet, listener);
            scheduleFirstDeferredMainCommand(state, listener);
            return;
        }
        failExactMainCommand("A5 exact Main command task lost its retained FIFO marker");
    }

    private static void failExactMainCommand(String message) {
        FailStops.rethrow(publishFatalFailure(new IllegalStateException(message)));
    }

    /** Candidate selected by pollMainIngressLocked, without removing it. */
    private static InboundPacket peekMainIngressLocked(PlayerState state) {
        if (!Thread.holdsLock(state)) throw new IllegalStateException("A5 Main ingress peek without state lock");
        if (state.causalRoutedCutoff != 0L) {
            if (noRoutedOrSoleRoutedAtTailLocked(state)) {
                InboundPacket sole = state.routedIngressCount == 1 ? state.mainIngress.peekLast() : null;
                if (sole != null && sole.routedSequence() <= state.causalRoutedCutoff) return sole;
                return state.mainIngress.peekFirst();
            }
            for (InboundPacket candidate : state.mainIngress) {
                if (state.netherReservation != null && candidate == state.netherReservation.marker) break;
                if (candidate.isRoutedMutation() && candidate.routedSequence() <= state.causalRoutedCutoff) {
                    return candidate;
                }
            }
        }
        return state.mainIngress.peekFirst();
    }

    /**
     * Selects the next Main envelope. Under an active causal cutoff, routed mutations up to the
     * cutoff run in FIFO order before ordinary packets so synchronous handler effects stay ordered.
     */
    private static InboundPacket pollMainIngressLocked(PlayerState state) {
        if (!Thread.holdsLock(state)) throw new IllegalStateException("A5 Main ingress poll without state lock");
        if (state.causalRoutedCutoff != 0L) {
            if (noRoutedOrSoleRoutedAtTailLocked(state)) {
                InboundPacket sole = state.routedIngressCount == 1 ? state.mainIngress.peekLast() : null;
                if (sole != null && sole.routedSequence() <= state.causalRoutedCutoff) {
                    state.mainIngress.pollLast();
                    accountRoutedRemovalLocked(state, sole);
                    return sole;
                }
            } else {
                var iterator = state.mainIngress.iterator();
                while (iterator.hasNext()) {
                    InboundPacket candidate = iterator.next();
                    if (state.netherReservation != null && candidate == state.netherReservation.marker) break;
                    if (candidate.isRoutedMutation() && candidate.routedSequence() <= state.causalRoutedCutoff) {
                        iterator.remove();
                        accountRoutedRemovalLocked(state, candidate);
                        return candidate;
                    }
                }
            }
            state.causalRoutedCutoff = 0L;
        }
        InboundPacket inbound = state.mainIngress.peekFirst();
        // Entity ordinal stays at FIFO head until its guarded body finishes; packets pop before handle().
        if (isMainEntityOrdinal(inbound)) return inbound;
        inbound = state.mainIngress.pollFirst();
        accountRoutedRemovalLocked(state, inbound);
        return inbound;
    }

    private static void accountRoutedRemovalLocked(PlayerState state, InboundPacket inbound) {
        if (inbound == null || !inbound.isRoutedMutation()) return;
        if (state.routedIngressCount <= 0) {
            throw new IllegalStateException("A5 routed ingress accounting underflow");
        }
        state.routedIngressCount--;
    }

    /**
     * Physical-Main packet replay. Keeps the task marker published through the Main-required
     * prefix; when an island-safe suffix reaches the head, releases the marker under the same
     * lock so the remaining queue acts as the next attach admission token.
     */
    private static void drainMainIngress(PlayerState state, ServerGamePacketListenerImpl listener) {
        boolean[] packetBodyEntered = new boolean[1];
        Throwable failure = null;
        ServerPlayer entityFallback = null;
        // Held across consecutive own-venue heads; released before any other head or loop exit.
        IslandRegistry.PIsland venueClaim = null;
        boolean disconnectedReturn = false;
        boolean leaseParked = false;
        if (ClockTrace.ENABLED) ClockTrace.ingress(listener.player, state.mainIngress.size());
        try {
        while (true) {
            InboundPacket inbound;
            boolean ownVenueHead;
            synchronized (state) {
                if ((state.deferredPhysicalDisconnect != null && state.pendingRealLate == null)
                        || state.netherReservation != null
                        && state.mainIngress.peekFirst() == state.netherReservation.marker) {
                    state.mainIngressScheduled = false;
                    break;
                }
                if (!state.mainIngressScheduled || state.listenerGate != listener) {
                    if (state.listenerGate == listener
                            && state.session.view().phase() == IslandPlayerTurnSession.Phase.DISCONNECTED) {
                        disconnectedReturn = true;
                        break;
                    }
                    failure = publishFatalFailure(FailStops.mergeFailure(failure,
                            new IllegalStateException("A5 Main ingress lost its listener gate")));
                    break;
                }
                IslandPlayerTurnSession.Phase phase = state.session.view().phase();
                if (phase != IslandPlayerTurnSession.Phase.MAIN) {
                    // Task was admitted against a MAIN token; any other phase means it overtook its handoff edge.
                    failure = publishFatalFailure(FailStops.mergeFailure(failure,
                            new IllegalStateException("A5 Main ingress overtook its MAIN ownership edge: " + phase)));
                    break;
                }
                if (parkBehindOwnMainLeaseLocked(state)) {
                    // Managed block inside the listener's own direct Main body pumped this drain; keep marker
                    // closed with no queued task so lease end reschedules it (resumeAfterOwnMainLeaseLocked).
                    leaseParked = true;
                    break;
                }
                if (!state.mainIngress.isEmpty()
                        && !shouldRunMainIngressHeadLocked(state, listener)
                        && !exactMainCommandTargetRetainedLocked(state, listener)) {
                    // Main-required prefix complete; reopen marker and leave island-safe suffix for next attach.
                    state.mainIngressScheduled = false;
                    break;
                }
                InboundPacket selected = peekMainIngressLocked(state);
                if (selected != null
                        && AsyncIslandPacketContinuations.isMainCommandPacket(selected.packet())
                        && !AsyncIslandPacketContinuations.exactMainCommandTaskActive(selected.packet(), listener)) {
                    // Only vanilla's tagged global-executor task may consume this command marker.
                    break;
                }
                inbound = pollMainIngressLocked(state);
                if (inbound == null) {
                    if (state.fallbackEntityAfterHandoff) {
                        convertDeferredFallbackToMarkerLocked(state, listener);
                        continue;
                    } else {
                        state.mainIngressScheduled = false;
                    }
                    break;
                }
                if (inbound.entityOrdinal()) {
                    if (state.mainIngressHandlerActive) {
                        failure = publishFatalFailure(FailStops.mergeFailure(failure,
                                new IllegalStateException("A5 Main entity ordinal overlapped a packet handler")));
                        break;
                    }
                    if (vanillaPacketIngressClosed(listener)) {
                        // stopServer has started: retire owed ordinal without a body so the FIFO continues.
                        try {
                            if (state.mainIngress.peekFirst() != inbound
                                    || state.mainEntityFallbackPending
                                    || state.activeMainEntityFallback != null) {
                                throw new IllegalStateException(
                                        "A5 Main entity ordinal shutdown retirement lost its FIFO boundary");
                            }
                            state.mainIngress.pollFirst();
                            accountMainEntityOrdinalCompletionLocked(state, inbound);
                        } catch (Throwable retirementFailure) {
                            failure = publishFatalFailure(FailStops.mergeFailure(failure, retirementFailure));
                            break;
                        }
                        continue;
                    }
                    try {
                        if (state.mainIngress.peekFirst() != inbound
                                || state.mainEntityFallbackPending
                                || state.activeMainEntityFallback != null
                                || state.owedMainEntityOrdinals <= 0) {
                            throw new IllegalStateException("A5 Main entity ordinal activation lost its FIFO boundary");
                        }
                        state.activeMainEntityFallback = inbound;
                        state.mainEntityFallbackAdmitted = false;
                        state.mainEntityFallbackPending = true;
                        entityFallback = fallbackPlayer(inbound);
                    } catch (Throwable activationFailure) {
                        failure = publishFatalFailure(FailStops.mergeFailure(failure, activationFailure));
                    }
                    break;
                }
                if (state.mainIngressHandlerActive) {
                    failure = publishFatalFailure(FailStops.mergeFailure(failure,
                            new IllegalStateException("A5 Main ingress entered two handler bodies concurrently")));
                    break;
                }
                if (state.mainEntityFallbackPending || state.activeMainEntityFallback != null) {
                    failure = publishFatalFailure(FailStops.mergeFailure(failure,
                            new IllegalStateException("A5 Main packet handler overlapped an entity ordinal")));
                    break;
                }
                ownVenueHead = state.mainInteractionPacket != inbound && isOwnVenueIngressHead(inbound, listener);
                if (state.mainExecutionLeases > 0) OWN_LEASE_INGRESS_HANDLERS.increment();
                state.mainIngressHandlerActive = true;
            }

            Throwable packetFailure = null;
            packetBodyEntered[0] = false;
            try {
                IslandRegistry.PIsland venue = ownVenueHead ? ownVenueIsland(inbound, listener) : null;
                if (venueClaim != null && venueClaim != venue && !endsClientTick(inbound)) {
                    IslandRegistry.PIsland released = venueClaim;
                    venueClaim = null;
                    IslandCommands.mainRelease(released);
                }
                boolean terminalDuringClaim = false;
                while (venue != null && venueClaim == null && !IslandCommands.mainHolds(venue)) {
                    // Blocking claim inherited by nested mainClaimScoped calls inside the body.
                    IslandCommands.mainClaim(venue);
                    venueClaim = venue;
                    // Wait may pump a routed disconnect or move; clean terminal disconnect skips deferred tick.
                    synchronized (state) {
                        terminalDuringClaim = inbound.listenerTick != null
                                && isExactCleanTerminalDisconnectLocked(state, listener.player, listener);
                    }
                    if (terminalDuringClaim) break;
                    // Re-check venue after a move pumped during wait: movement has no other claim.
                    IslandRegistry.PIsland now = ownVenueIsland(inbound, listener);
                    if (now == venue) break;
                    venueClaim = null;
                    IslandCommands.mainRelease(venue);
                    venue = now;
                }
                Runnable body = () -> {
                    packetBodyEntered[0] = true;
                    if (inbound.listenerTick != null) inbound.listenerTick.run();
                    else handle(inbound.packet, inbound.listener);
                };
                if (inbound.listenerTick == null
                        && hasInvalidBlockAckSequence(inbound.packet)
                        && listener.hasClientLoaded()
                        && vanillaHandlesQueuedPacket(inbound.packet, inbound.listener)) {
                    // Match PacketProcessor's connection-local rejection before admitting packet.handle.
                    RegionScheduler.throwWorkerFailureIfAny();
                    onPacketError(inbound.listener, inbound.packet,
                            new IllegalArgumentException("Expected packet sequence nr >= 0"));
                } else if (inbound.listenerTick != null) {
                    if (!terminalDuringClaim) replayMainListenerTick(state, listener, body);
                } else if (state.mainInteractionPacket == inbound
                        && !(inbound.packet instanceof ServerboundUseItemOnPacket)) {
                    // Block use retains its own target claim and spectator fence in PlayerInteractionOwnerMixin.
                    runFencedMainMutation("ordered interaction packet", body);
                } else {
                    RegionScheduler.runSuccessBodyIfHealthy(body);
                }
                if (inbound.listenerTick == null) {
                    RegionScheduler.runSuccessBodyIfHealthy(PACKETS_REPLAYED::increment);
                }
            } catch (RunningOnDifferentThreadException wrongThread) {
                packetFailure = publishFatalFailure(wrongThread);
            } catch (Throwable thrown) {
                // handle() already contained vanilla packet errors; anything escaping here is fatal.
                packetFailure = publishFatalFailure(thrown);
            }
            synchronized (state) {
                if (!state.mainIngressHandlerActive) {
                    packetFailure = publishFatalFailure(FailStops.mergeFailure(packetFailure,
                            new IllegalStateException("A5 Main ingress handler marker disappeared")));
                }
                state.mainIngressHandlerActive = false;
                if (packetFailure == null && state.mainInteractionPacket == inbound) {
                    state.mainInteractionPacket = null;
                }
                if (packetFailure != null && !packetBodyEntered[0]) {
                    try {
                        restoreMainIngressBeforeBodyLocked(state, inbound);
                    } catch (Throwable cleanup) {
                        packetFailure = publishFatalFailure(FailStops.mergeFailure(packetFailure, cleanup));
                    }
                }
            }
            if (packetFailure != null) {
                failure = publishFatalFailure(FailStops.mergeFailure(failure, packetFailure));
                try {
                    FAILURES.increment();
                } catch (Throwable cleanup) {
                    failure = publishFatalFailure(FailStops.mergeFailure(failure, cleanup));
                }
                // Keep marker closed and FIFO untouched; fail-stop boundary owns the suffix.
                break;
            }
        }
        } catch (Throwable escaping) {
            // Release venue claim on unexpected exit so later all-island quiesce does not spin on Main.
            if (venueClaim != null) {
                IslandRegistry.PIsland held = venueClaim;
                venueClaim = null;
                try {
                    IslandCommands.mainRelease(held);
                } catch (Throwable releaseFailure) {
                    escaping.addSuppressed(releaseFailure);
                }
            }
            throw escaping;
        }
        try {
            if (venueClaim != null) IslandCommands.mainRelease(venueClaim);
        } catch (Throwable releaseFailure) {
            failure = publishFatalFailure(FailStops.mergeFailure(failure, releaseFailure));
        }
        if (disconnectedReturn) {
            if (failure != null) FailStops.rethrow(publishFatalFailure(failure));
            // Disconnect moved commands to terminal FIFO; publish any deferred command pumped during that handler.
            scheduleFirstDeferredMainCommand(state, listener);
            return;
        }
        if (leaseParked) {
            if (failure != null) FailStops.rethrow(publishFatalFailure(failure));
            return;
        }
        if (failure != null) failure = publishFatalFailure(failure);
        if (failure == null && entityFallback != null) {
            try {
                publishMainEntityFallback(state, listener, entityFallback);
            } catch (Throwable publicationFailure) {
                failure = publishFatalFailure(FailStops.mergeFailure(failure, publicationFailure));
            }
        }
        if (failure != null) FailStops.rethrow(publishFatalFailure(failure));
        if (entityFallback == null) {
            scheduleFirstDeferredMainCommand(state, listener);
            finishReadyTrackingTopologyGap(state);
        }
    }

    /**
     * Heads whose only island venue is the player or root vehicle: deferred listener ticks, vehicle control,
     * movement, teleport ack, hotbar selection and same-island block use. Movement/hotbar handlers have no
     * owner wrapper on Main behind a Main-required packet; holding one claim across consecutive heads also avoids
     * letting the island start a new unit between them.
     */
    private static boolean isOwnVenueIngressHead(InboundPacket inbound, ServerGamePacketListenerImpl listener) {
        if (inbound.listenerTick != null) return true;
        Packet<?> packet = inbound.packet;
        return packet instanceof ServerboundMoveVehiclePacket
                || packet instanceof ServerboundPaddleBoatPacket
                || packet instanceof ServerboundPlayerInputPacket
                || packet instanceof ServerboundMovePlayerPacket
                || packet instanceof ServerboundAcceptTeleportationPacket
                || packet instanceof ServerboundSetCarriedItemPacket
                || packet instanceof ServerboundUseItemOnPacket;
    }

    /** Keeps a held movement claim across client-tick-end without taking a new claim of its own. */
    private static boolean endsClientTick(InboundPacket inbound) {
        return inbound.packet instanceof ServerboundClientTickEndPacket;
    }

    /** Live island an own-venue head would claim, or null when none is needed. */
    private static IslandRegistry.PIsland ownVenueIsland(InboundPacket inbound, ServerGamePacketListenerImpl listener) {
        ServerPlayer player = listener.player;
        if (player == null || !(player.level() instanceof ServerLevel level)) return null;
        RegionizedServer runtime = RegionScheduler.forLevel(level);
        if (runtime == null || !runtime.asyncActive || runtime.currentThreadHoldsAllClaims()) return null;
        Entity venue = inbound.listenerTick != null || inbound.packet instanceof ServerboundUseItemOnPacket
                ? player : player.getRootVehicle();
        IslandRegistry.PIsland owner = runtime.islandOwnerOfChunk(venue.chunkPosition().pack());
        // Keep one claim across a burst, but never take a second claim or pre-claim a spectator's fence.
        if (inbound.packet instanceof ServerboundUseItemOnPacket use
                && (player.isSpectator() || owner != runtime.islandOwnerOfChunk(ChunkPos.pack(use.hitResult().getBlockPos())))) {
            return null;
        }
        return owner == null || owner.retired ? null : owner;
    }

    /** Restore only a Main envelope whose scheduler permit refused before handle entry. */
    private static void restoreMainIngressBeforeBodyLocked(PlayerState state, InboundPacket inbound) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException("A5 Main ingress pre-body restore without state lock");
        }
        if (isMainEntityOrdinal(inbound)) {
            throw new IllegalStateException("A5 Main entity ordinal reached packet-envelope restore");
        }
        state.mainIngress.addFirst(inbound);
        if (inbound.isRoutedMutation()) {
            if (state.routedIngressCount >= MAX_ROUTED_MUTATIONS) {
                throw new IllegalStateException("A5 routed ingress accounting overflow during pre-body restore");
            }
            state.routedIngressCount++;
        }
    }

    /** Hands the listener-chain token to MAIN_SYNC; only its completion may expose an empty lane. */
    private static void publishMainEntityFallback(PlayerState state, ServerGamePacketListenerImpl listener,
                                                  ServerPlayer player) {
        if (!RegionScheduler.isActive()) {
            throw new IllegalStateException("A5 accepted Main entity ordinal lost its live region pool");
        }
        synchronized (state) {
            InboundPacket active = state.activeMainEntityFallback;
            if (!isActiveMainEntityOrdinalLocked(state, active)
                    || fallbackPlayer(active) != player
                    || active.listener() != listener) {
                throw new IllegalStateException("A5 Main entity ordinal publication lost its exact FIFO marker");
            }
        }
        try {
            RegionScheduler.queueMainSyncGuardedTick(player,
                    () -> admitMainEntityFallback(state, listener, player),
                    () -> finishMainEntityFallback(state, listener));
        } catch (Throwable publicationFailure) {
            Throwable failure = publishFatalFailure(publicationFailure);
            try {
                synchronized (state) {
                    // Leave accepted E marker active at FIFO head so failure never turns into a skipped tick.
                    if (!isActiveMainEntityOrdinalLocked(state, state.activeMainEntityFallback)) {
                        throw new IllegalStateException("A5 failed Main entity publication lost its marker");
                    }
                    verifyMainEntityOrdinalAccountingLocked(state);
                }
            } catch (Throwable cleanup) {
                failure = publishFatalFailure(FailStops.mergeFailure(failure, cleanup));
            }
            FailStops.rethrow(publishFatalFailure(failure));
        }
    }

    /**
     * Main-side ownership admission for one E marker. Entity liveness is checked later by
     * {@link RegionScheduler#drainMainSyncTicks()} (e.g. {@code /kill} sets {@code RemovalReason.KILLED}
     * without disconnecting); completion consumes a refused marker only on disconnect or player replacement.
     */
    private static boolean admitMainEntityFallback(PlayerState state, ServerGamePacketListenerImpl listener,
                                                   ServerPlayer player) {
        synchronized (state) {
            InboundPacket active = state.activeMainEntityFallback;
            boolean admitted = state.mainEntityFallbackPending
                    && state.mainIngressScheduled
                    && !state.mainDisconnectPending
                    && state.listenerGate == listener
                    && listener.player == player
                    && active != null
                    && state.mainIngress.peekFirst() == active
                    && active.listener() == listener
                    && fallbackPlayer(active) == player
                    && state.session.view().phase() == IslandPlayerTurnSession.Phase.MAIN;
            if (admitted) {
                if (state.mainEntityFallbackAdmitted) {
                    throw new IllegalStateException("A5 Main entity ordinal was admitted twice");
                }
                state.mainEntityFallbackAdmitted = true;
                state.ordinalTickCount = player.tickCount;
                if (active == state.cutTurnOrdinal) {
                    state.cutTurnOrdinal = null;
                    if (player.tickCount != state.cutTurnTickCount) {
                        // Cut-turn packets mounted the player and the vehicle already ticked them as a passenger.
                        CUT_TURNS_TICKED_BY_VEHICLE.increment();
                        return false;
                    }
                }
            }
            return admitted;
        }
    }

    /** Physical-Main completion edge for one ordered fallback body. */
    private static void finishMainEntityFallback(PlayerState state, ServerGamePacketListenerImpl listener) {
        boolean drainInline = false;
        synchronized (state) {
            try {
                if (!state.mainEntityFallbackPending
                        && !state.mainIngressScheduled
                        && isExactCleanTerminalDisconnectLocked(state, listener.player, listener)) {
                    return;
                }
                if (!state.mainEntityFallbackPending
                        || !state.mainIngressScheduled
                        || state.listenerGate != listener) {
                    throw new IllegalStateException("A5 Main entity fallback lost its listener-lifetime chain token");
                }
                if (!state.mainEntityFallbackAdmitted) {
                    // Disconnect completed while a pre-existing MAIN_HANDOFF still owns DISCONNECTED:
                    // keep E retained for that closer rather than silently consuming an unentered tick.
                    if (physicalDisconnectHandoffOwnsOrdinalLocked(state, listener.player, listener)) {
                        TERMINAL_PRE_BODY_CANCELLATIONS.increment();
                        return;
                    }
                    if (playerReplacementRetiresOrdinalLocked(state, listener)) {
                        REPLACEMENT_PRE_BODY_CANCELLATIONS.increment();
                    } else {
                        throw new IllegalStateException("A5 Main entity ordinal lost exact cancellation authority");
                    }
                }
                InboundPacket completed = state.activeMainEntityFallback;
                if (state.cutTurnOrdinal != null && state.mainEntityFallbackAdmitted) {
                    // An earlier unit's ordinal ran before the cut turn's ordinal; advance baseline tickCount.
                    state.cutTurnTickCount += fallbackPlayer(completed).tickCount - state.ordinalTickCount;
                }
                completeMainEntityOrdinalLocked(state, completed);
                if (state.fallbackEntityAfterHandoff) {
                    convertDeferredFallbackToMarkerLocked(state, listener);
                }
                if (state.mainIngress.isEmpty()) {
                    state.mainIngressScheduled = false;
                } else if (shouldRunMainIngressHeadLocked(state, listener)) {
                    // Drain inline inside MAIN_SYNC so backlogs catch up instead of falling behind 20 Hz.
                    drainInline = true;
                } else {
                    state.mainIngressScheduled = false;
                }
            } catch (Throwable failure) {
                // Keep state lock held until fatal failure is globally visible.
                FailStops.rethrow(publishFatalFailure(failure));
            }
        }
        if (drainInline) drainMainIngress(state, listener);
        finishReadyTrackingTopologyGap(state);
    }

    /**
     * No-body receipt for vanilla respawn/shadow replacement: same listener, live player pointer changed,
     * and the old marker's player is removed ({@code /kill} keeps the same player until respawn).
     */
    private static boolean playerReplacementRetiresOrdinalLocked(
            PlayerState state, ServerGamePacketListenerImpl listener) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException("A5 player replacement ordinal receipt checked without state lock");
        }
        InboundPacket active = state.activeMainEntityFallback;
        if (listener == null
                || state.mainEntityFallbackAdmitted
                || !state.mainIngressScheduled
                || state.mainDisconnectPending
                || state.listenerGate != listener
                || !isActiveMainEntityOrdinalLocked(state, active)
                || active.listener() != listener
                || state.session.view().phase() != IslandPlayerTurnSession.Phase.MAIN) {
            return false;
        }
        ServerPlayer replaced = fallbackPlayer(active);
        ServerPlayer replacement = listener.player;
        return replaced.connection == listener
                && replaced.isRemoved()
                && replacement != null
                && replacement != replaced
                && replacement.connection == listener;
    }

    /**
     * Non-entered E ownership retained when a physical disconnect finished while a pre-existing
     * MAIN_HANDOFF still owns terminalization via {@code terminalizeMainListenerLocked}.
     */
    private static boolean physicalDisconnectHandoffOwnsOrdinalLocked(
            PlayerState state, ServerPlayer player, ServerGamePacketListenerImpl listener) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException("A5 physical disconnect ordinal receipt checked without state lock");
        }
        if (player == null || listener == null
                || !(listener instanceof AsyncIslandListenerAccess access)
                || access.fabrolia$asyncIslandPlayerState() != state
                || state.listenerGate != listener
                || listener.player != player || player.connection != listener
                || !state.mainDisconnectPending
                || state.terminalDisconnectListener != null
                || state.terminalDisconnectPlayer != null) {
            return false;
        }
        IslandPlayerTurnSession.View view = state.session.view();
        IslandPlayerTurnSession.OwnerStamp owner = view.owner();
        return isMainHandoffPhase(view.phase())
                && owner != null
                && owner.playerIdentity() == player
                && owner.listenerIdentity() == listener;
    }

    private static void finishMainHandoff(PlayerState state, ServerPlayer player,
                                          IslandPlayerTurnSession.MainHandoff<InboundPacket> handoff,
                                          boolean scheduleEntityTick) {
        List<IslandPlayerTurnSession.PacketEnvelope<InboundPacket>> packets;
        synchronized (state) {
            packets = state.session.completeMainHandoff(handoff).orElse(null);
            if (packets == null) {
                FailStops.rethrow(publishFatalFailure(new IllegalStateException(
                        "A5 Main closer lost its exact MAIN_HANDOFF transaction")));
            }
        }

        Throwable failure = null;
        TrackingTopologyGap topologyGap = null;
        ServerGamePacketListenerImpl listener =
                handoff.oldOwner().listenerIdentity() instanceof ServerGamePacketListenerImpl game ? game : null;
        synchronized (state) {
            if (listener == null) {
                failure = publishFatalFailure(FailStops.mergeFailure(failure, new IllegalStateException(
                        "A5 MAIN handoff lost its play-listener identity")));
            } else {
                // Prepend detached island prefix to the single listener FIFO so continuations and routed work share one
                // order.
                try {
                    prependMainIngressLocked(state, listener, packets);
                } catch (Throwable cleanup) {
                    failure = publishFatalFailure(FailStops.mergeFailure(failure, cleanup));
                }
            }

            boolean publishedMain = false;
            try {
                if (!state.session.finishMainHandoff(handoff)) {
                    throw new IllegalStateException("A5 MAIN handoff could not publish its final MAIN owner");
                }
                publishedMain = true;
                TrackingTopologyGap candidate = state.trackingTopologyGap;
                if (candidate != null) {
                    if (candidate.state != state
                            || candidate.player != player
                            || candidate.listener != listener
                            || candidate.tracker != state.trackingPublication.tracker()
                            || candidate.sessionEpoch != handoff.oldOwner().sessionEpoch()) {
                        throw new IllegalStateException("A5 MAIN handoff crossed its topology-gap receipt");
                    }
                    topologyGap = candidate;
                }
                clearTrackingPublicationBindingLocked(state);
            } catch (Throwable cleanup) {
                failure = publishFatalFailure(FailStops.mergeFailure(failure, cleanup));
            }

            if (failure != null) {
                // Keep admission closed on failure until outer continuation publishes fatal.
                state.eligible = false;
                state.lifecycleInvalidated = true;
            }

            boolean terminalDisconnect = false;
            if (failure == null && publishedMain && state.mainDisconnectPending
                    && state.deferredPhysicalDisconnect == null && listener != null) {
                try {
                    if (!terminalizeMainListenerLocked(state, listener)) {
                        throw new IllegalStateException("A5 handoff could not close a pending disconnect");
                    }
                    terminalDisconnect = true;
                } catch (Throwable cleanup) {
                    // Routed work fails-stop only after DISCONNECTED and marker cleanup are published.
                    terminalDisconnect = state.session.view().phase() == IslandPlayerTurnSession.Phase.DISCONNECTED;
                    failure = publishFatalFailure(FailStops.mergeFailure(failure, cleanup));
                }
            }

            if (failure == null && !terminalDisconnect) {
                state.eligible = false;
                boolean publishEntityFallback = scheduleEntityTick || state.fallbackEntityAfterHandoff;
                state.lifecycleInvalidated = false;
                state.auditedLifecycleMutationPending = false;
                state.hardLifecycleExitPending = false;
                state.deathLateLifecycleEpoch = -1L;
                state.fallbackEntityAfterHandoff = false;

                if (publishedMain && listener != null) {
                    if (publishEntityFallback) {
                        try {
                            // Any listener tick skipped by Main's connection tick runs right behind this entity body.
                            enqueueOwedBodyLocked(state, listener, listener.player, APPEND_FALLBACK_MARKER);
                        } catch (Throwable cleanup) {
                            failure = publishFatalFailure(FailStops.mergeFailure(failure, cleanup));
                        }
                    }
                    if (failure == null && !state.mainIngress.isEmpty()) {
                        try {
                            armMainIngressIfRequiredLocked(state, listener);
                        } catch (Throwable cleanup) {
                            failure = publishFatalFailure(FailStops.mergeFailure(failure, cleanup));
                        }
                    }
                }
                IslandRegistry.PIsland listed = state.listedIsland;
                if (listed != null) listed.playerStates.remove(state);
                if (state.listedIsland == listed) state.listedIsland = null;
            }
            if (failure != null || terminalDisconnect) topologyGap = null;
        }
        if (failure != null) FailStops.rethrow(publishFatalFailure(failure));
        if (topologyGap != null) IslandEntityTracking.finishTopologyGapPublicationOnMain(topologyGap);
    }

    /**
     * Re-check a retained gap receipt after a Main prefix completes (tracker owns tracker -> PlayerState lock order).
     */
    private static void finishReadyTrackingTopologyGap(PlayerState state) {
        TrackingTopologyGap receipt;
        synchronized (state) {
            receipt = state.trackingTopologyGap;
        }
        if (receipt != null) IslandEntityTracking.finishTopologyGapPublicationOnMain(receipt);
    }

    private static boolean isMainHandoffPhase(IslandPlayerTurnSession.Phase phase) {
        return phase == IslandPlayerTurnSession.Phase.MAIN_HANDOFF
                || phase == IslandPlayerTurnSession.Phase.MAIN_DRAINING;
    }

    private static boolean isEnteredPlayerBodyPhase(IslandPlayerTurnSession.Phase phase) {
        return phase == IslandPlayerTurnSession.Phase.EARLY_RUNNING
                || phase == IslandPlayerTurnSession.Phase.EARLY_DONE
                || phase == IslandPlayerTurnSession.Phase.LATE_RUNNING;
    }

    private static void clearTrackingPublicationBindingLocked(PlayerState state) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException("A5 tracking binding cleanup without state lock");
        }
        state.trackingPublication.clear();
    }

    static boolean isActiveIslandTurnPhase(IslandPlayerTurnSession.Phase phase) {
        return phase == IslandPlayerTurnSession.Phase.EARLY_RESERVED
                || phase == IslandPlayerTurnSession.Phase.EARLY_RUNNING
                || phase == IslandPlayerTurnSession.Phase.EARLY_DONE
                || phase == IslandPlayerTurnSession.Phase.LATE_RUNNING
                || phase == IslandPlayerTurnSession.Phase.TRANSFERRING;
    }

    static boolean isIslandListenerOwnedPhase(IslandPlayerTurnSession.Phase phase) {
        return phase == IslandPlayerTurnSession.Phase.ISLAND_READY
                || phase == IslandPlayerTurnSession.Phase.EARLY_RESERVED
                || phase == IslandPlayerTurnSession.Phase.EARLY_RUNNING
                || phase == IslandPlayerTurnSession.Phase.EARLY_DONE
                || phase == IslandPlayerTurnSession.Phase.LATE_RUNNING
                || phase == IslandPlayerTurnSession.Phase.MAIN_HANDOFF
                || phase == IslandPlayerTurnSession.Phase.MAIN_DRAINING
                || phase == IslandPlayerTurnSession.Phase.TRANSFERRING;
    }

    /**
     * Publish primary into the first-wins server-fatal slot so BlockableEventLoop cannot swallow it as a skipped task.
     */
    static Throwable publishFatalFailure(Throwable primary) {
        if (primary == null) return new NullPointerException("A5 fatal failure is required");
        return RegionScheduler.publishFatalAndSelectWinner(primary);
    }

    private static void runFailStopMainTask(Runnable task) {
        try {
            RegionScheduler.runSuccessBodyIfHealthy(task);
        } catch (Throwable failure) {
            FailStops.rethrow(publishFatalFailure(failure));
        }
    }

    /** Clean Vanish's ThreadLocal ACTIVE_ENTITY on exceptional listener exit without linking the optional mod. */
    private static Throwable cleanupKnownListenerFailureState(ServerPlayer player, Throwable primary) {
        try {
            Class<?> arguments = Class.forName("me.drex.vanish.util.Arguments", false,
                    AsyncIslandPlayerTicks.class.getClassLoader());
            Object value = arguments.getField("ACTIVE_ENTITY").get(null);
            if (value instanceof ThreadLocal<?> active && active.get() == player) {
                active.remove();
            }
        } catch (ClassNotFoundException ignored) {
            // Optional compatibility branch.
        } catch (Throwable cleanup) {
            primary = FailStops.mergeFailure(primary, cleanup);
        }
        return primary;
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> T rethrowAs(Throwable failure) throws T {
        throw (T) failure;
    }
}
