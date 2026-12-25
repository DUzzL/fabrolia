package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.config.FabroliaConfig;
import com.axalotl.fabrolia.common.mixin.network.ServerCommonPacketListenerAccessor;
import net.minecraft.core.BlockPos;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketListener;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.PacketType;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.RunningOnDifferentThreadException;
import net.minecraft.server.TickTask;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.PortalProcessor;
import net.minecraft.world.level.block.NetherPortalBlock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.HashSet;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * A5: player simulation owned by an autonomous async island.
 *
 * <p>{@link RegionalPlayerEntityTicksV2} holds the runtime gate. Unsupported owed L bodies rendezvous with Main before entry,
 * retaining their source unit and exact permit. A supported player's turn is one owner transaction:
 *
 * <ol>
 *   <li>claim the exact player/listener/island/lifecycle session and capture the inbound
 *       packet FIFO tail;</li>
 *   <li>replay that prefix on the island owner, then run the ordinary guarded entity
 *       consumer at its region ordinal;</li>
 *   <li>after the island BE phase, run the real listener's complete {@code tick()}
 *       bracket once; Carpet's exact fake subclass already performs doTick in its
 *       combined entity consumer and therefore has no late half.</li>
 * </ol>
 *
 * <p>The MC-free {@link IslandPlayerTurnSession} is the linearization authority.  Once
 * an island body enters, the token can be contained but never retried on Main.
 */
public final class AsyncIslandPlayerTicks {

    private static final Logger LOGGER = LoggerFactory.getLogger("Fabrolia-A5-Players");
    private static final String CARPET_FAKE = "carpet.patches.EntityPlayerMPFake";

    private static final ThreadLocal<TurnContext> TURN = new ThreadLocal<>();
    private static final ThreadLocal<TurnContext> PACKET_REPLAY = new ThreadLocal<>();

    private static final PacketType<RoutedMutationPacket> ROUTED_MUTATION_TYPE =
            new PacketType<>(PacketFlow.SERVERBOUND,
                    Identifier.fromNamespaceAndPath(
                            "fabrolia", "a5_routed_player_mutation"));

    private static final LongAdder REAL_EARLY = new LongAdder();
    private static final LongAdder REAL_LATE = new LongAdder();
    private static final LongAdder CARPET_COMBINED = new LongAdder();
    private static final LongAdder PACKETS_QUEUED = new LongAdder();
    private static final LongAdder PACKETS_REPLAYED = new LongAdder();
    private static final LongAdder MAIN_FALLBACKS = new LongAdder();
    /** FIX11 c3: lifecycle handoffs that owed the current tick, E bodies dropped as already owed, owed listener ticks queued. */
    static final LongAdder HANDOFF_OWED_TICKS = new LongAdder();
    static final LongAdder HANDOFF_OWED_DEDUPES = new LongAdder();
    static final LongAdder HANDOFF_OWED_LISTENERS = new LongAdder();
    /**
     * FIX11 c4 (diagnostic): Main's connection tick of T found a player in a Main handoff whose
     * island did not run its listener tick of T and nothing owed it (a decision count: the
     * listener tick is queued behind the entity body of T, now or once it is queued;
     * {@link #SKIP_LOST} counts the lost ones).
     */
    static final LongAdder HANDOFF_LISTENER_SKIPS = new LongAdder();
    /**
     * FIX11 c4 (item 2): such listener ticks queued at once behind an entity body of T that was
     * already pending on Main.
     */
    static final LongAdder HANDOFF_SKIP_QUEUED = new LongAdder();
    /**
     * FIX11 c4 (item 2): Main handoffs landed at the post-tick boundary because a listener tick of
     * the tick waited behind them; and those Main could not land (stale, not accepted, already run).
     */
    static final LongAdder LANDED_SKIP_HANDOFFS = new LongAdder();
    /** FIX11 c5 (item 7): the part of {@link #LANDED_SKIP_HANDOFFS} landed before the skip wait. */
    static final LongAdder LANDED_SKIP_HANDOFFS_BEFORE_WAIT = new LongAdder();
    static final LongAdder SKIP_HANDOFF_MISSES = new LongAdder();
    /** Main reached an accepted Main handoff continuation while a lifecycle body of its player ran. */
    static final LongAdder HANDOFF_BODY_WAITS = new LongAdder();
    /**
     * FIX11 26.4 (owner question 13, the logout tick): vanilla's connection loop ticks a listener
     * only while its channel is open and drops a closed one before its listener tick, so the
     * disconnect tick has the entity body without doTick; {@code Connection.tick} drops a channel
     * that closed during the listener tick right after it, in the same tick. A listener tick that
     * runs outside that loop (an island's late half, which runs before Main's connection
     * tick) makes both checks around it, and a channel still open after it counts as open for this
     * tick's connection loop: a close in between is handled in the next tick, as in vanilla when the
     * channel closes after the loop. Switch: {@code -Dfabrolia.d12.closedListener=false} (the d7L
     * order).
     */
    static final boolean CLOSED_LISTENER_SKIP =
            Boolean.parseBoolean(System.getProperty("fabrolia.d12.closedListener", "true"));
    /** Owner question 13: listener ticks skipped because the channel had already closed. */
    static final LongAdder CLOSED_LISTENER_SKIPS = new LongAdder();
    /**
     * Owner question 13: closed connections Main's connection loop kept for one more tick because
     * their listener tick of this tick ran outside the loop on a channel still open after it.
     */
    static final LongAdder CLOSED_LISTENER_DEFERRALS = new LongAdder();
    /**
     * Owner question 13 (diagnostic): disconnects handled in a tick whose listener tick ran outside
     * the connection loop on a channel still open after it (a kick, which vanilla also handles at
     * once, or a close the deferral did not cover).
     */
    static final LongAdder DISCONNECTS_AFTER_ISLAND_LISTENER = new LongAdder();
    /**
     * Owner question 13 (diagnostic): listener ticks outside the loop that ran on an open channel which was
     * closed after them (vanilla's {@code Connection.tick} then drops it in the same tick).
     */
    static final LongAdder CLOSED_LISTENER_CLOSED_DURING = new LongAdder();
    /**
     * Owner question 13: listener ticks outside the loop that ran on a channel already closed, because the
     * connection loop of their tick had found it open before (vanilla ran the listener tick there).
     */
    static final LongAdder CLOSED_LISTENER_AFTER_LOOP = new LongAdder();
    /**
     * Owner question 13 (diagnostic): closed connections of a live player that Main's connection loop drops
     * (not kept), by the state of the player's turn of this tick: no listed island; its listener turn of this
     * tick already ran outside the loop (run or skipped); no such turn yet but its island finished the tick;
     * no such turn yet and its island has not finished the tick (the player then loses E and D of the tick).
     */
    static final LongAdder CLOSED_LOOP_DROPS_NO_ISLAND = new LongAdder();
    static final LongAdder CLOSED_LOOP_DROPS_TURN_DONE = new LongAdder();
    static final LongAdder CLOSED_LOOP_DROPS_UNIT_DONE = new LongAdder();
    static final LongAdder CLOSED_LOOP_DROPS_UNIT_OPEN = new LongAdder();
    /** Owner question 13: Main's waits for the island turn of a player whose channel closed. */
    static final LongAdder CLOSED_TURN_WAITS = new LongAdder();
    static final LongAdder CLOSED_TURN_WAIT_NANOS = new LongAdder();
    static final AtomicLong CLOSED_TURN_WAIT_MAX_NANOS = new AtomicLong();
    /** Owner question 13: such waits that ended at their bound (the player then loses that E). */
    static final LongAdder CLOSED_TURN_TIMEOUTS = new LongAdder();
    /** Owner question 13: not waited for, the island lags or Main held a claim or a fence. */
    static final LongAdder CLOSED_TURN_LAGGING = new LongAdder();
    static final LongAdder CLOSED_TURN_SKIPS = new LongAdder();
    /** FIX11 c4 (diagnostic): a recorded cut turn of another tick, dropped at the landing. */
    static final LongAdder CUT_TURN_STALE = new LongAdder();
    /** FIX11 c4 (diagnostic): a cut turn whose handoff was staged by a lifecycle body (not recorded). */
    static final LongAdder CUT_TURN_UNRECORDED = new LongAdder();
    /** FIX11 c4 (diagnostic): the state of the last lost listener tick (see {@link #SKIP_LOST}). */
    static volatile String lastSkipLoss = "-";
    /**
     * FIX11 c4 (diagnostic): Main's connection tick skipped the listener tick of a Main-phase player
     * behind an admission cut whose island had not run its turn of the tick yet (a decision count:
     * the island may still run that turn; {@link #SKIP_LOST} counts the lost ones).
     */
    static final LongAdder CUT_LISTENER_SKIPS = new LongAdder();
    /**
     * FIX11 26.4 (item 2): Main's connection tick left the listener tick of a Main-phase player to the
     * island that is about to admit it (the venue skip), noted like {@link #CUT_LISTENER_SKIPS}.
     */
    static final LongAdder VENUE_LISTENER_SKIPS = new LongAdder();
    /**
     * FIX11 26.4 (owner question 12): Main's connection tick ran the listener tick of such a player
     * itself, because Main had already run the player's entity body of the tick
     * ({@link #venueListenerSkipLocked}).
     */
    static final LongAdder VENUE_MAIN_BODY_LISTENERS = new LongAdder();
    /** Direct Main listener ticks queued behind a Nether transfer captured during their claim wait. */
    static final LongAdder DIRECT_LISTENER_NETHER_QUEUED = new LongAdder();
    /** Chat second stages published at the head of a Main ingress FIFO ({@link #enqueueChatStageTwo}). */
    static final LongAdder CHAT_STAGE_TWO_AT_HEAD = new LongAdder();
    /**
     * Command tasks that a body of the same listener further up the stack pumped (a handler of its Main
     * ingress, a command task of the listener, or the listener's own direct Main body under its lease),
     * deferred until that body ended: on the queued path, its late recheck and the terminal path. A
     * deferral only for an older FIFO or retained predecessor is not counted.
     */
    static final LongAdder NESTED_COMMAND_DEFERRALS = new LongAdder();
    /**
     * Diagnostic (review finding 2): Main ingress handler bodies and Main command bodies of a listener
     * that started while a Main execution lease of the same listener was held further up the stack
     * (its direct listener tick, whose vanilla managed block pumped the server queue). Both stay 0:
     * such a drain or command task waits for the lease ({@link #OWN_LEASE_WAITS}).
     */
    static final LongAdder OWN_LEASE_INGRESS_HANDLERS = new LongAdder();
    static final LongAdder OWN_LEASE_COMMAND_TASKS = new LongAdder();
    /**
     * Main ingress drains and command tasks of a listener that a managed block inside the listener's own
     * direct Main body pumped, and that wait until that body's lease ends ({@link #resumeAfterOwnMainLeaseLocked}).
     */
    static final LongAdder OWN_LEASE_WAITS = new LongAdder();
    /**
     * FIX11 26.4 (owner question 12): the cut skip queued the listener tick on Main instead of leaving
     * it to the island, because Main had already run or queued the player's entity body of the tick
     * ({@link #cutListenerSkipLocked}).
     */
    static final LongAdder CUT_MAIN_BODY_LISTENERS = new LongAdder();
    /**
     * FIX11 c4 (item 2): listener ticks Main's connection tick left to the player's island, by
     * outcome: the island ran the player's turn; the island fell back to a Main entity body and the
     * listener tick was queued behind it; neither, also not after the wait ({@link #SKIP_LATE_TIMEOUT}
     * and the counters after it): that doTick was dropped (FIX11 c5: recorded in {@link #lastSkipLoss}).
     */
    static final LongAdder SKIP_ISLAND_RAN = new LongAdder();
    static final LongAdder SKIP_RECOVERED = new LongAdder();
    static final LongAdder SKIP_LOST = new LongAdder();
    /** FIX11 c4 (item 2): Main's post-tick waits for such an island (bounded by the order's wait). */
    static final LongAdder SKIP_WAITS = new LongAdder();
    static final LongAdder SKIP_WAIT_NANOS = new LongAdder();
    static final java.util.concurrent.atomic.AtomicLong SKIP_WAIT_MAX_NANOS =
            new java.util.concurrent.atomic.AtomicLong();
    static final LongAdder SKIP_TIMEOUTS = new LongAdder();
    /**
     * FIX11 c5 (item 2, {@link PlayerState#lateSkips}): skipped listener ticks whose wait ended
     * before they resolved, by cause (Main's bound, the island's unit of the tick ended, the sweep
     * at a later landing, a later skip of the same player), and how each resolved after it: the
     * island ran the turn; a Main entity body of the tick was queued and the listener tick right
     * behind it ({@link #SKIP_LATE_MAX_TICKS}: the most Main ticks after the skipped one). c4 cleared
     * the marker instead, and such a listener tick was dropped. {@link #SKIP_LOST} counts the ones
     * that resolved neither way (dropped).
     */
    static final LongAdder SKIP_LATE_TIMEOUT = new LongAdder();
    static final LongAdder SKIP_LATE_UNIT_ENDED = new LongAdder();
    static final LongAdder SKIP_LATE_SWEEP = new LongAdder();
    static final LongAdder SKIP_LATE_OVERWRITE = new LongAdder();
    static final LongAdder SKIP_LATE_ISLAND_RAN = new LongAdder();
    static final LongAdder SKIP_LATE_RECOVERED = new LongAdder();
    static final java.util.concurrent.atomic.AtomicLong SKIP_LATE_MAX_TICKS =
            new java.util.concurrent.atomic.AtomicLong();
    /**
     * FIX11 c5 (item 2), the ledger of the kept listener ticks: marks still armed when their player
     * disconnected ({@code ABANDONED}) and marks armed right now ({@code OPEN}). At any read,
     * timeout + unitEnded + sweep + overwrite = islandRan + recovered + lost + abandoned + open.
     */
    static final LongAdder SKIP_LATE_ABANDONED = new LongAdder();
    static final LongAdder SKIP_LATE_OPEN = new LongAdder();
    /** FIX11 c4 (diagnostic): the same skip with an owed listener tick of another tick (a stale owe). */
    static final LongAdder HANDOFF_LISTENER_STALE = new LongAdder();
    /** FIX11 c4: owed handoffs and Main-owned entity bodies landed before Main's connection tick. */
    static final LongAdder LANDED_HANDOFFS = new LongAdder();
    /** FIX11 c4 (item 2): packet-prefix handoffs of a cut turn landed before the connection tick. */
    static final LongAdder LANDED_CUT_TURNS = new LongAdder();
    /** FIX11 c4 (item 2): such handoffs Main found still unaccepted after the bound (not landed). */
    static final LongAdder CUT_TURN_MISSES = new LongAdder();
    static final LongAdder LANDED_INGRESS = new LongAdder();
    /** FIX11 c4: a Main listener tick queued behind its entity body (it runs after the connection tick). */
    static final LongAdder MAIN_LISTENER_QUEUED = new LongAdder();
    private static final LongAdder TERMINAL_PRE_BODY_CANCELLATIONS = new LongAdder();
    private static final LongAdder REPLACEMENT_PRE_BODY_CANCELLATIONS = new LongAdder();
    private static final LongAdder POST_PHYSICS_HANDOFFS = new LongAdder();
    private static final LongAdder FAILURES = new LongAdder();
    private static final int MAX_ROUTED_MUTATIONS = 4_096;

    /**
     * A client decides how many packet continuations (book edits) it produces, so
     * they must never reach {@link #MAX_ROUTED_MUTATIONS}, whose overflow stops the
     * server: with this many unprocessed routed entries of one player, further
     * continuations of that player's packets are dropped. A vanilla client sends
     * one book edit per closed book screen, and the lane is drained every Main
     * tick; a burst of 6000 empty book edits stopped the server without a save
     * before this bound (2026-11-18).
     */
    static final int MAX_CLIENT_ROUTED_MUTATIONS = 256;

    /** What became of a routed mutation offered for a packet of the player's own client. */
    public enum ClientRoutedOffer {
        /** Appended to the player's routed lane. */
        ACCEPTED,
        /** A5 does not own this listener: the caller keeps the vanilla path. */
        NOT_OWNED,
        /** Discarded: the listener is disconnecting, or its client has too many outstanding. */
        DROPPED
    }

    private enum ReplayDisposition {
        CONTINUE_ENTITY,
        LIFECYCLE_HANDOFF,
        PACKET_HANDOFF,
        DISCONNECT
    }

    /**
     * A Main stall may let autonomous island cadence publish several distinct player
     * ordinals before physical Main finishes the first one.  Keep that backlog bounded,
     * but never coalesce it: overflow is a fail-stop before publication, not a skipped
     * vanilla body.
     */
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
     * Per-listener ownership state. The first player lifecycle object supplies the
     * storage, then the listener binding keeps that same sequencer across respawn and
     * Carpet shadow replacement. All {@code mainIngress*} fields are guarded by this
     * object's monitor.
     */
    public static final class PlayerState {
        final IslandPlayerTurnSession<InboundPacket> session =
                new IslandPlayerTurnSession<>();
        final AtomicLong nextSessionEpoch = new AtomicLong(1L);
        final ArrayDeque<InboundPacket> mainIngress = new ArrayDeque<>();
        /** Exact command identities retained in FIFO order after terminal clear. */
        final ArrayDeque<Packet<?>> terminalMainCommands = new ArrayDeque<>();
        final ConcurrentLinkedQueue<PredictedBlockChange> predictedBlockChanges =
                new ConcurrentLinkedQueue<>();
        ServerGamePacketListenerImpl listenerGate;
        NetherPortalPlayerAccess.PlayerReservation netherReservation;
        ServerGamePacketListenerImpl terminalDisconnectListener;
        ServerPlayer terminalDisconnectPlayer;
        boolean mainIngressScheduled;
        boolean mainIngressHandlerActive;
        /** Exact unentered interaction held ahead of every later decoded packet. */
        InboundPacket mainInteractionPacket;
        boolean mainEntityFallbackPending;
        boolean mainEntityFallbackAdmitted;
        InboundPacket activeMainEntityFallback;
        int owedMainEntityOrdinals;
        long nextMainEntityOrdinal = 1L;
        /**
         * Published by the authenticated island turn or physical Main under this
         * state monitor, but sampled by the island turn at several fail-fast
         * boundaries where taking the monitor would invert its ownership edge. Volatile is the
         * cross-thread publication contract; compound disconnect transitions remain
         * serialized by the state monitor.
         */
        volatile boolean mainDisconnectPending;
        /** State lock: the exact teardown callback retained behind a real player's late slot. */
        DeferredPhysicalDisconnect deferredPhysicalDisconnect;
        /** State lock: from early completion through the late slot (including any Main replay). */
        PendingLate pendingRealLate;
        int mainExecutionLeases;
        /**
         * State lock: a Main ingress drain or a command task of this listener was pumped by a managed block
         * inside the listener's own direct Main body (held lease, no handler active) and waits for it. Vanilla
         * keeps the player's play packets in {@code PacketProcessor} until the next tick there, so they must
         * not run inside the player's own tick. The last lease to end resumes the listener
         * ({@link #resumeAfterOwnMainLeaseLocked}).
         */
        boolean mainIngressLeaseParked;
        int routedIngressCount;
        long nextRoutedSequence = 1L;
        long causalRoutedCutoff;
        int lastIslandListenerServerTick = Integer.MIN_VALUE;
        ServerPlayer lastIslandListenerPlayer;
        /**
         * Owner question 13: the server tick (and player) through whose connection loop the channel
         * counts as open, because a listener tick of that tick ran outside the loop and the channel
         * was still open after it.
         */
        int connectedThroughTick = Integer.MIN_VALUE;
        ServerPlayer connectedThroughPlayer;
        /**
         * Owner question 13 (diagnostic): the server tick of this player's last listener turn outside the
         * connection loop (run or skipped), under this monitor.
         */
        int listenerTurnTick = Integer.MIN_VALUE;
        long listenerTurnL = NO_UNIT_TICK;
        ServerPlayer listenerTurnPlayer;
        /**
         * Owner question 13: the server tick whose connection loop found this player's channel open (vanilla
         * then runs its listener tick); a listener turn of that tick outside the loop that comes after it runs
         * once even if the channel closed since. Under this monitor; consumed by that turn.
         */
        int loopOpenTick = Integer.MIN_VALUE;
        long loopOpenL = NO_UNIT_TICK;
        ServerPlayer loopOpenPlayer;
        /**
         * State lock: the packets that the unit {@link #headToken} of {@link #headOwner} takes end at
         * {@link #headCutoff}. Its head cut them ({@link AsyncIslandPlayerTicks#replayHeadPackets}).
         */
        IslandPlayerTurnSession.OwnerStamp headOwner;
        long headToken;
        long headCutoff;
        /** State lock: the open-channel receipt a packet turn of that head got
         *  ({@link AsyncIslandPlayerTicks#connectedForConnectionTick}), for the permit of the player's
         *  entity turn. */
        boolean headOpenedAtMainLoop;
        volatile IslandRegistry.PIsland listedIsland;
        volatile boolean eligible;
        /** Exact self-tracker generation and authorized cadence, under this monitor. */
        final TrackingPublicationBinding<IslandTrackedEntityAccess, IslandRegistry.PIsland>
                trackingPublication = new TrackingPublicationBinding<>();
        /** One topology-gap tracker continuation owned by the current Main handoff. */
        TrackingTopologyGap trackingTopologyGap;
        volatile boolean lifecycleInvalidated;
        /** Audited wrapper mutation with an expected lifecycle-epoch advance. */
        volatile boolean auditedLifecycleMutationPending;
        /** Terminal subset of audited lifecycle mutations; never a topology fallback. */
        volatile boolean hardLifecycleExitPending;
        /** Exact post-bump epoch authorized only by the ServerPlayer.die wrapper. */
        volatile long deathLateLifecycleEpoch = -1L;
        /**
         * Exact wrapper-body depth and its structural Main-handoff completion edge.
         * A closer created by a lifecycle mutation is retained here until the last
         * exact wrapper body and its fence cleanup have succeeded. A failed wrapper
         * cancels and rolls back that closer without ever publishing a successor.
         */
        volatile int lifecycleMutationBodyDepth;
        Throwable lifecycleMutationFailure;
        MainHandoffContinuation pendingLifecycleHandoff;
        /**
         * State lock: an accepted continuation whose queued task ran while a lifecycle body of
         * this player was active. It holds no queued task; the body's depth-zero edge
         * ({@link #finishLifecycleMutationBody}) queues it again.
         */
        MainHandoffContinuation parkedCloser;
        volatile boolean fallbackEntityAfterHandoff;
        /** FIX11 c3: the game tick of this player's last island late turn. */
        volatile long lastIslandTurnL = Long.MIN_VALUE;
        /** State lock: the source's served ordinal and the Main tick in which it entered. */
        long handoffSourceL = Long.MIN_VALUE;
        long handoffSourceMainL = Long.MIN_VALUE;
        /**
         * FIX11 c4 (item 2), state lock: the Main handoff an island published in its unit
         * {@link #cutTurnL} instead of the player's turn of that tick (a packet prefix that must run
         * on Main first). Main lands it before its connection tick of that tick
         * ({@link #landBeforeConnections}), so the player's entity body and doTick of the tick run
         * there instead of being lost to the handoff.
         */
        MainHandoffContinuation cutTurnCloser;
        long cutTurnL = Long.MIN_VALUE;
        /** State lock: the continuation the last direct Main handoff publication offered, until it has run. */
        MainHandoffContinuation publishedCloser;
        /**
         * FIX11 c3: Main's tick whose bodies a lifecycle handoff owes this player (see
         * {@link #oweHandoffTickLocked}): the E ordinal, queued at the mutation, and the listener
         * tick, queued at Main's connection tick of that tick. {@code Long.MIN_VALUE}: none.
         */
        long owedHandoffEntityL = Long.MIN_VALUE;
        long owedHandoffListenerL = Long.MIN_VALUE;
        /** FIX11 c4: the queued Main ingress task, which Main may run early ({@link #landBeforeConnections}). */
        MainIngressTask queuedIngressTask;
        /**
         * FIX11 c4 (item 2), state lock: Main's tick whose listener tick the connection tick left to
         * the player's island (the island was to run its turn), with that listener tick's body. If
         * the island falls back to a Main entity body of that tick instead, the listener tick is
         * queued right behind it ({@link #appendSkippedListenerLocked}). {@code Long.MIN_VALUE}: none.
         */
        long connSkippedL = Long.MIN_VALUE;
        Runnable connSkippedBody;
        ServerGamePacketListenerImpl connSkippedListener;
        /**
         * FIX11 c4 (item 2), state lock: the tick of the last Main entity ordinal queued for this
         * player (the queuing island's tick, else Main's). While an ordinal is still owed, the entity
         * body of that tick has not run yet.
         */
        long lastEntityOrdinalL = Long.MIN_VALUE;
        /**
         * FIX11 c4 (item 2), state lock: Main's tick whose listener tick was queued behind a pending
         * entity body while the player was in a Main handoff. Main lands that handoff at its
         * post-tick boundary of the tick ({@link #landBeforeConnections}), so the entity body and
         * the listener tick run before the next {@code #tick} head. {@code Long.MIN_VALUE}: none.
         */
        long handoffQueuedL = Long.MIN_VALUE;
        /**
         * FIX11 c5 (item 2), state lock: skipped listener ticks ({@link #connSkippedL}) whose wait
         * ended before they resolved (Main's bound at its post-tick boundary, the island's unit of
         * the tick ended, the sweep at a later landing, or a later skip of the same player). Each
         * stays armed until the island ran that turn, or a Main entity body of that tick was queued
         * (its listener tick is queued right behind it: the doTick runs late, never dropped), or
         * neither ({@link #lateSkipResolveAtLanding}: counted and recorded). Null or empty: none.
         */
        java.util.ArrayDeque<LateSkip> lateSkips;
        /**
         * State lock: Main's ticks whose connection tick found the player with its island and left the
         * listener tick to it, until the island runs it, and the last of those bodies. Once the player is
         * Main's, no connection tick of them will come any more: Main runs such a listener tick behind the
         * entity body of its tick, which the island queues ({@link #appendSkippedListenerLocked}) or the
         * player's vehicle brings ({@link #noteMainEntityBody}).
         */
        final RecentTicks islandListeners = new RecentTicks();
        Runnable islandListenerBody;
        ServerGamePacketListenerImpl islandListener;
        /** State lock: the turn an island cut, until the entity body Main owes for it is queued. */
        CutTurn cutTurn;
        /**
         * State lock: that queued entity body, and the player's tick count at the cut, raised by the bodies of
         * later ticks that stand in front of it ({@link #finishMainEntityFallback}).
         */
        InboundPacket cutTurnOrdinal;
        int cutTurnTickCount;
        /** State lock: the player's tick count when Main began the entity body it is running. */
        int ordinalTickCount;
        /** State lock: the ticks whose entity body Main ran without an ordinal ({@link #noteMainEntityBody}). */
        final RecentTicks mainBodies = new RecentTicks();
        /** State lock: the ticks whose listener tick Main's connection tick ran or queued itself. */
        final RecentTicks mainListeners = new RecentTicks();
    }

    /** An island handed {@code player} to Main in its unit {@code l}, before the player's turn of that tick. */
    private record CutTurn(long l, ServerPlayer player, int tickCount) {
    }

    /** FIX11 c5 (item 2): a skipped listener tick of tick {@code l} kept past its wait. */
    private record LateSkip(long l, Runnable body, ServerGamePacketListenerImpl listener,
                            IslandRegistry.PIsland venue, String cause) {
    }

    /**
     * A queued decision is not yet a Main body. The task identity under PlayerState
     * arbitrates between the server queue, early landing, and island admission.
     * Once Main takes it, mainIngressScheduled stays closed throughout the drain.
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

    /**
     * FIX11 c4: lifecycle handoff batches that owe the tick Main is in (a routed {@code tp},
     * {@code kill} or dimension change of a player that had not ticked it). Physical Main only.
     */
    private static final ArrayDeque<LifecycleHandoffBatch> OWED_BATCHES = new ArrayDeque<>();

    private enum TrackingPublicationDisposition {
        NONE,
        OWED,
        SUPPRESSED
    }

    /**
     * Exact self-tracker obligation transferred with an island-to-Main close.
     * Identity is the receipt: it is installed under tracker -> PlayerState and
     * consumed only after that same session has published MAIN.
     */
    static final class TrackingTopologyGap {
        private final PlayerState state;
        private final ServerPlayer player;
        private final ServerGamePacketListenerImpl listener;
        private final IslandTrackedEntityAccess tracker;
        private final long sessionEpoch;
        /**
         * Monotonic publication state. Lifecycle invalidation may move NONE or
         * OWED to SUPPRESSED; no path may restore a suppressed old generation.
         */
        private TrackingPublicationDisposition publicationDisposition;

        private TrackingTopologyGap(
                PlayerState state, ServerPlayer player,
                ServerGamePacketListenerImpl listener,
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

        InboundPacket(Packet<?> packet, PacketListener listener,
                      long routedSequence) {
            this(packet, listener, routedSequence, false, null, 0L, null, ARRIVALS.incrementAndGet());
        }

        static InboundPacket entityOrdinal(ServerGamePacketListenerImpl listener,
                                            ServerPlayer player, long ordinal) {
            return new InboundPacket(null, listener, 0L, true,
                    Objects.requireNonNull(player, "player"), ordinal, null, 0L);
        }

        static InboundPacket listenerTick(ServerGamePacketListenerImpl listener, Runnable body) {
            return new InboundPacket(null, listener, 0L, false, null, 0L,
                    Objects.requireNonNull(body, "body"), 0L);
        }

        InboundPacket {
            Objects.requireNonNull(listener, "listener");
            if (entityOrdinal) {
                if (packet != null || routedSequence != 0L || fallbackPlayer == null
                        || fallbackOrdinal <= 0L || listenerTick != null) {
                    throw new IllegalArgumentException(
                            "invalid A5 Main entity-ordinal envelope");
                }
            } else if (listenerTick != null) {
                if (packet != null || routedSequence != 0L
                        || fallbackPlayer != null || fallbackOrdinal != 0L) {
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

    /**
     * Optional-mod mutation body. Routed mutations are deliberately committed on
     * physical Main through the listener-lifetime FIFO; the three owner arguments are
     * therefore null. Keeping this shape avoids coupling optional-mod adapters to the
     * packet implementation while making an accidental island commit fail visibly.
     */
    @FunctionalInterface
    public interface RoutedPlayerMutation {
        void run(RegionizedServer runtime, Region region, IslandRegistry.PIsland island);
    }

    /**
     * In-process only; exact-class packet policy intentionally routes it to Main. The command of another mod
     * belongs to the player object that it named. The second part of a client's own packet
     * ({@code ofConnection}) belongs to the connection and takes the player it has by then, as vanilla's
     * callback does.
     */
    private record RoutedMutationPacket(PlayerState expectedState,
                                        ServerPlayer expectedPlayer,
                                        String operation,
                                        RoutedPlayerMutation mutation,
                                        boolean ofConnection)
            implements Packet<ServerGamePacketListenerImpl>, InProcessListenerPacket {

        @Override
        public PacketType<? extends Packet<ServerGamePacketListenerImpl>> type() {
            return ROUTED_MUTATION_TYPE;
        }

        @Override
        public void handle(ServerGamePacketListenerImpl listener) {
            synchronized (expectedState) {
                if (expectedState.listenerGate != listener
                        || expectedState.session.view().phase()
                        != IslandPlayerTurnSession.Phase.MAIN
                        || !expectedState.mainIngressScheduled
                        || !expectedState.mainIngressHandlerActive) {
                    throw new IllegalStateException(
                            "A5 routed player mutation '" + operation
                                    + "' lost its exact Main listener session");
                }
            }
            run(listener);
        }

        /**
         * Physical Main, which owns the listener's player. A player who died is still the listener's player and
         * the command works on them, as in vanilla. After a respawn the named object is out of use: the
         * command ends with it.
         */
        private void run(ServerGamePacketListenerImpl listener) {
            if (!ofConnection
                    && (listener.player != expectedPlayer || expectedPlayer.connection != listener)) {
                LOGGER.debug("Dropped '{}' for {}, who respawned in the meantime",
                        operation, expectedPlayer.getScoreboardName());
                return;
            }
            runFencedRoutedMutation(operation, mutation);
        }
    }

    /**
     * Runs one rare physical-Main mutation while every autonomous island is
     * quiescent. Worker callers must publish through the listener FIFO instead;
     * blocking there while holding an island claim would deadlock this fence.
     */
    public static void runFencedMainMutation(String operation, Runnable mutation) {
        Objects.requireNonNull(mutation, "mutation");
        MinecraftServer physicalOwner = ParallelProcessor.getServer();
        if (physicalOwner != null
                && !RegionalPlayerEntityTicksV2.isPhysicalServerThread(physicalOwner)) {
            throw new IllegalStateException(
                    "fenced Main mutation '" + operation + "' entered off physical Main");
        }
        runFencedRoutedMutation(operation,
                (runtime, region, island) -> mutation.run());
    }

    /**
     * Carpet action-pack commands are not uniformly player-local: mount/dismount
     * mutate a ride component and drop spawns an entity. The command wrapper returns
     * as soon as this FIFO entry is accepted, so its original command fence is no
     * longer live when physical Main reaches the body. Re-establish the ordinary
     * all-island mutation window here; this is a rare operator action, never a
     * per-player/per-unit barrier.
     */
    private static void runFencedRoutedMutation(String operation,
                                                RoutedPlayerMutation mutation) {
        boolean asyncLive = IslandCommands.requiresMainFence();
        // The caller decides about another mod's exception: a packet handler reports it, an entity tick
        // on Main ends the server with it.
        VanillaOutcome<Void> outcome = new VanillaOutcome<>();
        Runnable body = () -> outcome.run(() -> mutation.run(null, null, null));
        HandedOver.Waiting waiting = asyncLive ? HandedOver.beforeFence(body) : null;
        boolean tookFence;
        try {
            tookFence = asyncLive && IslandCommands.quiesceAllExcept(null);
        } finally {
            if (waiting != null) waiting.ends();
        }
        // Diagnostics only: one count per all-island fence this mutation took.
        // A mutation nested in an already held fence window takes none.
        if (tookFence) MainFallbackStats.FENCES.increment(operation);
        if (asyncLive && !tookFence && !IslandCommands.fenceWindowHeld()) {
            throw new IllegalStateException(
                    "A5 routed player mutation '" + operation
                            + "' could not establish its Main world fence");
        }
        Throwable failure = null;
        try {
            RegionScheduler.runSuccessBodyIfHealthy(waiting == null ? body : waiting::runOnce);
        } catch (Throwable thrown) {
            // Select W before releasing the existing command/lifecycle fence.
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
                return FailStops.mergeFailure(primary, new IllegalStateException(
                        "A5 Main execution lease finished twice"));
            }
            finished = true;
            if (!runOriginal || state == null) return primary;
            ServerGamePacketListenerImpl commandListener = null;
            synchronized (state) {
                if (state.mainExecutionLeases <= 0) {
                    return publishFatalFailure(FailStops.mergeFailure(primary, new IllegalStateException(
                            "A5 Main execution lease accounting underflow")));
                }
                state.mainExecutionLeases--;
                if (state.mainExecutionLeases == 0 && state.mainIngressLeaseParked) {
                    state.mainIngressLeaseParked = false;
                    // A failed body is already the fail-stop winner; nothing runs after it.
                    if (primary == null) {
                        // Decide and reschedule in the same cut as the last lease's end, so no
                        // other body observes the released lease before the parked work is armed.
                        try {
                            commandListener = resumeAfterOwnMainLeaseLocked(state);
                        } catch (Throwable resumeFailure) {
                            return publishFatalFailure(FailStops.mergeFailure(primary, resumeFailure));
                        }
                    }
                }
            }
            if (commandListener != null) {
                // It rereads the FIFO under the state lock and publishes the deferred task outside
                // it, as every caller does.
                try {
                    scheduleFirstDeferredMainCommand(state, commandListener);
                } catch (Throwable resumeFailure) {
                    return publishFatalFailure(FailStops.mergeFailure(primary, resumeFailure));
                }
            }
            return primary;
        }

        /**
         * Execute the exact physical-Main listener body while this admission receipt
         * remains held.  A body failure selects W before {@link #finish(Throwable)}
         * releases the lease; cleanup is then merged behind that same winner.
         */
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
                    failure = state == null
                            ? peerFailure : publishFatalFailure(peerFailure);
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

        private MainDisconnectScope(PlayerState state,
                                    ServerGamePacketListenerImpl listener) {
            this.state = state;
            this.listener = listener;
        }

        /** Select an entered disconnect-body failure before terminalizing this scope. */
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
                    failure = state == null
                            ? peerFailure : publishFatalFailure(peerFailure);
                }
            }
            if (failure != null) {
                FailStops.rethrow(state == null ? failure : publishFatalFailure(failure));
            }
        }

        @Override
        public void close() {
            if (closed) throw new IllegalStateException(
                    "A5 Main disconnect scope closed twice");
            closed = true;
            Throwable failure = null;
            if (terminalizationArmed) {
                try {
                    finishPhysicalMainDisconnect(state, listener);
                } catch (Throwable terminalFailure) {
                    // The fence is mandatory ownership cleanup. Preserve the exact
                    // terminal failure as W, release every island, then rethrow W.
                    failure = state == null
                            ? terminalFailure : publishFatalFailure(terminalFailure);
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
        /** Under state: either source execution was selected, or a Main marker may reserve the slot. */
        boolean sourceListenerSelected;
        /** Under state: the tracking snapshot released this turn's self tracker to a Main late transfer. */
        boolean trackingReleasedToMainLate;
        InboundPacket mainListenerMarker;
        ListenerTurnAdmission mainListenerAdmission;
        int mainListenerServerTick;

        PendingLate(PlayerState state, ServerPlayer player,
                    ServerGamePacketListenerImpl listener,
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

        /** Caller holds state. Recheck the source on each use; the session phase is a separate proof. */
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
        /** A turn at the unit head: packets, no entity body. */
        boolean packetsOnly;
        boolean serverPlayerTickEntered;
        boolean packetBodyEntered;

        TurnContext(PlayerState state, ServerPlayer player,
                    IslandRegistry.PIsland island,
                    IslandPlayerTurnSession.OwnerStamp owner,
                    IslandPlayerTurnSession.EarlyPermit<InboundPacket> permit,
                    boolean late) {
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

    private record PredictedBlockChange(
            long position, IslandPlayerTurnSession.OwnerStamp owner) {}

    public static boolean enabledForAsync() {
        return RegionalPlayerEntityTicksV2.enabled() && RegionScheduler.anyAsyncActive();
    }

    static boolean enabledForAsync(RegionizedServer rs) {
        return rs != null && rs.asyncActive && RegionalPlayerEntityTicksV2.enabled();
    }

    /**
     * FIX11 c3: physical Main. True when no island session owns {@code player}'s tick: Main ticks it,
     * or its handoff to Main is in flight. The island that owns its chunk may attach it next.
     */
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

    /** Listener-lifetime identity is independent of eligibility for island simulation. */
    private static PlayerState bindListenerIdentity(ServerGamePacketListenerImpl listener) {
        AsyncIslandListenerAccess listenerAccess = (AsyncIslandListenerAccess) listener;
        PlayerState bound = listenerAccess.fabrolia$asyncIslandPlayerState();
        if (bound != null) return bound;
        if (!(listener.player instanceof AsyncIslandPlayerAccess access)) return null;
        listenerAccess.fabrolia$bindAsyncIslandPlayerState(
                access.fabrolia$asyncIslandPlayerState());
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
     * Main's optional chunk-view reconciliation owns both the player session
     * and its island. Coordinates alone are not authority while an old-owner
     * turn is crossing a boundary. The claim comes first and goes last, as in a
     * turn of the island: a lease that an island at work can see sends the
     * player's tick to Main, although the view only waits for the next one. The
     * lease also prevents a new island from rebinding an idle session after our
     * snapshot.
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
     * No turn of the player runs or is on its way, and nobody but {@code owner} can start one. After a split the
     * session can still belong to one island while another one has the player's chunk.
     */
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
     * Transfers a detached self-tracker through the exact already-quiescent A5
     * session close. The rebuild caller owns every island claim and the tracker
     * monitor; no player body is manufactured by this tracker-only handoff.
     */
    static boolean handoffTrackingTopologyGapLocked(
            ServerPlayer player, IslandTrackedEntityAccess tracker) {
        return handoffTrackingTopologyGapLocked(
                player, tracker, player == null ? null : classifyPlayer(player));
    }

    /** {@code kind} is {@link #classifyPlayer}'s answer; a test player subclass passes its own. */
    static boolean handoffTrackingTopologyGapLocked(
            ServerPlayer player, IslandTrackedEntityAccess tracker,
            IslandPlayerTurnSession.PlayerKind kind) {
        if (player == null || tracker == null || !Thread.holdsLock(tracker)) {
            throw new IllegalStateException(
                    "A5 topology-gap tracker handoff without tracker lock");
        }
        if (!(player instanceof AsyncIslandPlayerAccess) || kind == null) return false;
        if (!IslandEntityTracking.currentLivePlayerTrackerLocked(tracker, player)
                || tracker.fabrolia$islandTrackingOwner() != null) {
            throw new IllegalStateException(
                    "A5 topology-gap handoff lost its detached live self-tracker");
        }
        if (!(player.level() instanceof ServerLevel level)) {
            throw new IllegalStateException("A5 topology-gap handoff lost its level");
        }
        RegionizedServer runtime = RegionScheduler.forLevel(level);
        if (runtime == null || runtime.level != level
                || physicalMain(player) != MinecraftThreadCheck.YES
                || !runtime.currentThreadHoldsAllClaims()
                || runtime.islandOwnerOfChunk(player.chunkPosition().pack()) != null) {
            throw new IllegalStateException(
                    "A5 topology-gap handoff lacks its physical-Main all-claims gap");
        }

        PlayerState state = state(player);
        synchronized (state) {
            IslandPlayerTurnSession.View view = state.session.view();
            IslandPlayerTurnSession.OwnerStamp owner = view.owner();
            IslandPlayerTurnSession.Phase phase = view.phase();
            ServerGamePacketListenerImpl listener = player.connection;
            if (owner == null) return false;
            requireTopologyGapBindingLocked(
                    state, player, listener, owner, kind, tracker, phase);
            if (phase != IslandPlayerTurnSession.Phase.ISLAND_READY
                    && phase != IslandPlayerTurnSession.Phase.MAIN_HANDOFF) {
                throw new IllegalStateException(
                        "A5 topology-gap handoff observed non-quiescent phase " + phase);
            }
            TrackingTopologyGap existing = state.trackingTopologyGap;
            if (existing != null) {
                if (existing.state != state || existing.player != player
                        || existing.listener != listener || existing.tracker != tracker
                        || existing.sessionEpoch != owner.sessionEpoch()) {
                    throw new IllegalStateException(
                            "A5 topology-gap handoff crossed an existing tracker receipt");
                }
                if (tracker.fabrolia$hasPendingIslandPairings()
                        && existing.publicationDisposition
                        != TrackingPublicationDisposition.SUPPRESSED) {
                    existing.publicationDisposition =
                            TrackingPublicationDisposition.OWED;
                }
                return true;
            }
            TrackingTopologyGap receipt = new TrackingTopologyGap(
                    state, player, listener, tracker, owner.sessionEpoch(),
                    TrackingPublicationDisposition.OWED);
            state.trackingTopologyGap = receipt;
            state.eligible = false;
            state.lifecycleInvalidated = true;
            if (phase == IslandPlayerTurnSession.Phase.ISLAND_READY) {
                MainFallbackStats.HANDOFFS.increment("topology gap");
            }
            if (phase == IslandPlayerTurnSession.Phase.ISLAND_READY
                    && !scheduleMainHandoffLocked(state, player, false)) {
                state.trackingTopologyGap = null;
                throw new IllegalStateException(
                        "A5 topology-gap tracker could not enter its exact Main handoff");
            }
            return true;
        }
    }

    /** Caller holds {@code state}. Fails stop unless the exact binding holds. */
    private static void requireTopologyGapBindingLocked(
            PlayerState state, ServerPlayer player, ServerGamePacketListenerImpl listener,
            IslandPlayerTurnSession.OwnerStamp owner, IslandPlayerTurnSession.PlayerKind kind,
            IslandTrackedEntityAccess tracker, IslandPlayerTurnSession.Phase phase) {
        String broken = topologyGapBindingFailuresLocked(
                state, player, listener, owner, kind, tracker, phase);
        if (broken != null) {
            // Name every broken leg: the 3.0.1 stand crash with this message
            // could not be attributed because eleven conditions shared it.
            throw new IllegalStateException(
                    "A5 topology-gap handoff lost its exact player/session binding: "
                            + broken + " (player=" + player.getScoreboardName()
                            + " phase=" + phase + " sessionEpoch="
                            + owner.sessionEpoch() + ")");
        }
    }

    /** Caller holds {@code state}. The exact binding a topology-gap handoff
     *  requires; {@code null} when it holds, else every broken leg by name. */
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
        // A soft audited mutation (same-level teleport, mount) schedules its own
        // Main handoff once its wrapper body has retired. A topology rebuild that
        // runs before that handoff drains and leaves the player in an ownerless
        // cell hands the tracker to that same in-flight handoff: the receipt is
        // OWED, as updateTrackingTopologyGapForLifecycleLocked makes it when the
        // soft mutation arrives after the receipt. Reproduced 2026-10-25 by ten
        // RCON teleports into pens without an island (the 3.0.1 stand crash).
        // A hard exit keeps its own leg below.
        if (state.auditedLifecycleMutationPending
                && phase != IslandPlayerTurnSession.Phase.MAIN_HANDOFF) {
            broken.append(" auditedLifecycleMutationPending");
        }
        if (state.hardLifecycleExitPending) broken.append(" hardLifecycleExitPending");
        if (state.lifecycleInvalidated && phase != IslandPlayerTurnSession.Phase.MAIN_HANDOFF) {
            broken.append(" lifecycleInvalidated");
        }
        return broken.isEmpty() ? null : broken.substring(1);
    }

    /**
     * Installs the exact route shield before a post-physics source tracker is
     * detached. Caller owns tracker -> PlayerState; a hard lifecycle exit keeps
     * the receipt only as a monotonic no-publication shield.
     */
    static void handoffPostPhysicsTrackingGapLocked(
            PendingLate pending, IslandTrackedEntityAccess tracker,
            boolean suppressPublication) {
        if (pending == null || tracker == null || !Thread.holdsLock(tracker)
                || !Thread.holdsLock(pending.state)) {
            throw new IllegalStateException(
                    "A5 post-physics tracker handoff without tracker -> state lock");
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
                || !IslandEntityTracking.currentLivePlayerTrackerLocked(
                tracker, pending.player)
                || !state.trackingPublication.matches(tracker, pending.owner)
                || tracker.fabrolia$islandTrackingOwner() != source
                || !source.pendingEntityUpdates.contains(tracker)) {
            throw new IllegalStateException(
                    "A5 post-physics tracker handoff lost its exact source binding");
        }
        if (!suppressPublication
                && (pending.player.connection != pending.listener
                || state.mainDisconnectPending
                || state.hardLifecycleExitPending
                || classifyPlayer(pending.player) != owner.kind())) {
            throw new IllegalStateException(
                    "A5 publishable post-physics tracker handoff lost live authority");
        }
        if (state.trackingTopologyGap != null) {
            throw new IllegalStateException(
                    "A5 post-physics tracker handoff crossed an existing receipt");
        }
        TrackingPublicationDisposition disposition = suppressPublication
                ? TrackingPublicationDisposition.SUPPRESSED
                : tracker.fabrolia$hasPendingIslandPairings()
                ? TrackingPublicationDisposition.OWED
                : TrackingPublicationDisposition.NONE;
        state.trackingTopologyGap = new TrackingTopologyGap(
                state, pending.player, pending.listener, tracker,
                pending.owner.sessionEpoch(), disposition);
        state.eligible = false;
        state.lifecycleInvalidated = true;
    }

    /** Exact receipt shield while its accepted Main closer owns publication. */
    static boolean ownsTrackingTopologyGap(
            ServerPlayer player, IslandTrackedEntityAccess tracker) {
        if (player == null || tracker == null || !Thread.holdsLock(tracker)
                || !(player instanceof AsyncIslandPlayerAccess)) return false;
        PlayerState state = state(player);
        synchronized (state) {
            TrackingTopologyGap receipt = state.trackingTopologyGap;
            if (receipt == null) return false;
            if (receipt.state != state || receipt.player != player
                    || receipt.tracker != tracker
                    || !state.mainDisconnectPending
                    && receipt.publicationDisposition
                    != TrackingPublicationDisposition.SUPPRESSED
                    && receipt.listener != player.connection) {
                throw new IllegalStateException(
                        "A5 topology-gap publication crossed its exact receipt");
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
                throw new IllegalStateException(
                        "A5 topology-gap receipt lost its Main-close authority");
            }
            // A terminal/hard lifecycle close owns tracker retirement. Until that
            // cleanup commits, suppress stale publication without manufacturing a
            // replacement body for a dead listener.
            if (state.mainDisconnectPending) {
                receipt.publicationDisposition =
                        TrackingPublicationDisposition.SUPPRESSED;
            } else if (receipt.publicationDisposition
                    != TrackingPublicationDisposition.SUPPRESSED) {
                receipt.publicationDisposition = TrackingPublicationDisposition.OWED;
            }
            return true;
        }
    }

    /**
     * Tracker-side terminal barrier for a hard lifecycle close. A pre-close VMP
     * caller holding this tracker observes SUPPRESSED before the receipt is cleared.
     */
    static boolean suppressTrackingTopologyGapIfRequired(
            TrackingTopologyGap receipt) {
        if (receipt == null || !Thread.holdsLock(receipt.tracker)) {
            throw new IllegalStateException(
                    "A5 topology-gap suppression without tracker lock");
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
                throw new IllegalStateException(
                        "A5 terminal topology-gap lost its exact receipt");
            }
            if (receipt.publicationDisposition
                    != TrackingPublicationDisposition.SUPPRESSED) return false;
            if (phase != IslandPlayerTurnSession.Phase.MAIN
                    || receipt.state.trackingPublication.tracker() != null
                    || receipt.state.trackingPublication.sessionEpoch() != -1L) {
                throw new IllegalStateException(
                        "A5 suppressed topology-gap lost its terminal Main binding");
            }
            receipt.state.trackingTopologyGap = null;
            return true;
        }
    }

    /**
     * Caller holds the receipt's tracker. A pure read: true when the receipt ended
     * without a publication, i.e. it is no longer installed and its session
     * disconnected or its tracker retired. This is the terminal state that
     * {@link #suppressTrackingTopologyGapIfRequired} accepts; anything else is false.
     */
    static boolean trackingTopologyGapRetiredLocked(TrackingTopologyGap receipt) {
        if (receipt == null || !Thread.holdsLock(receipt.tracker)) {
            throw new IllegalStateException(
                    "A5 topology-gap retirement read without tracker lock");
        }
        synchronized (receipt.state) {
            return receipt.state.trackingTopologyGap == null
                    && (receipt.state.session.view().phase()
                    == IslandPlayerTurnSession.Phase.DISCONNECTED
                    || receipt.tracker.fabrolia$islandTrackingState()
                    == IslandTrackedEntityAccess.TRACKING_RETIRED);
        }
    }

    /**
     * Read the one-shot body obligation only after the ordered Main listener/entity
     * prefix is terminal. A null result leaves the receipt installed for that
     * prefix's exact completion edge; it is not a retry or a skipped body.
     */
    static Boolean trackingTopologyGapPublicationIfReady(
            TrackingTopologyGap receipt) {
        if (receipt == null || !Thread.holdsLock(receipt.tracker)) {
            throw new IllegalStateException(
                    "A5 topology-gap obligation read without tracker lock");
        }
        synchronized (receipt.state) {
            if (receipt.state.trackingTopologyGap != receipt
                    || receipt.publicationDisposition
                    == TrackingPublicationDisposition.SUPPRESSED
                    || receipt.state.session.view().phase()
                    != IslandPlayerTurnSession.Phase.MAIN
                    || receipt.player.connection != receipt.listener
                    || receipt.listener.player != receipt.player
                    || receipt.state.trackingPublication.tracker() != null
                    || receipt.state.trackingPublication.sessionEpoch() != -1L) {
                throw new IllegalStateException(
                        "A5 topology-gap obligation lost its exact Main receipt");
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
                throw new IllegalStateException(
                        "A5 topology-gap receipt found an unarmed Main entity ordinal");
            }
            return receipt.publicationDisposition
                    == TrackingPublicationDisposition.OWED;
        }
    }

    /** Consume the exact gap receipt after its optional publication attempt. */
    static void completeTrackingTopologyGap(
            TrackingTopologyGap receipt, boolean publicationAttempted) {
        if (receipt == null || !Thread.holdsLock(receipt.tracker)) {
            throw new IllegalStateException(
                    "A5 topology-gap completion without tracker lock");
        }
        synchronized (receipt.state) {
            TrackingPublicationDisposition expected = publicationAttempted
                    ? TrackingPublicationDisposition.OWED
                    : TrackingPublicationDisposition.NONE;
            if (receipt.state.trackingTopologyGap != receipt
                    || receipt.publicationDisposition != expected
                    || receipt.state.session.view().phase()
                    != IslandPlayerTurnSession.Phase.MAIN
                    || receipt.player.connection != receipt.listener
                    || receipt.listener.player != receipt.player
                    || receipt.state.trackingPublication.tracker() != null
                    || receipt.state.trackingPublication.sessionEpoch() != -1L) {
                throw new IllegalStateException(
                        "A5 topology-gap completion lost its exact Main receipt");
            }
            receipt.state.trackingTopologyGap = null;
        }
    }

    /** Compare-clear performed while the retiring exact tracker monitor is held. */
    static void clearTrackingPublicationTracker(
            ServerPlayer player, IslandTrackedEntityAccess tracker) {
        if (!(player instanceof AsyncIslandPlayerAccess) || tracker == null) return;
        PlayerState state = state(player);
        synchronized (state) {
            state.trackingPublication.retire(tracker);
            if (state.trackingTopologyGap != null
                    && state.trackingTopologyGap.tracker == tracker) {
                state.trackingTopologyGap = null;
            }
        }
    }

    /** Exact player ownership predicate used by island entity publication. */
    static boolean ownsTrackingPublication(ServerPlayer player,
                                             IslandRegistry.PIsland island) {
        if (!(player instanceof AsyncIslandPlayerAccess) || island == null) return false;
        PlayerState state = state(player);
        synchronized (state) {
            return ownsTrackingPublicationLocked(state, player, island);
        }
    }

    /** Holds the exact PlayerState edge across the ServerEntity state machine. */
    static boolean runTrackingPublicationIfOwned(ServerPlayer player,
                                                  IslandRegistry.PIsland island,
                                                  Runnable publication) {
        if (!(player instanceof AsyncIslandPlayerAccess) || island == null) return false;
        PlayerState state = state(player);
        synchronized (state) {
            if (!ownsTrackingPublicationLocked(state, player, island)) return false;
            try {
                publication.run();
            } catch (Throwable failure) {
                // ServerEntity publication is an entered vanilla body.  Select the
                // generation winner before releasing the exact PlayerState ownership
                // edge; a later tracker/player publication must not observe a partially
                // advanced tracker state.
                FailStops.rethrow(publishFatalFailure(failure));
            }
            return true;
        }
    }

    private static boolean ownsTrackingPublicationLocked(
            PlayerState state, ServerPlayer player, IslandRegistry.PIsland island) {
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
     * A physical disconnect retained behind an entered late slot that the source island
     * still owns (EARLY_DONE or LATE_RUNNING): Main has not started any teardown, the island
     * runs or transfers the owed listener tick and closes the turn, and the retained callback
     * runs only after that. Until then the island keeps the self tracker's cadence; a Main
     * publication would detach it under the running turn.
     *
     * <p>Whatever the slot's Main marker says. The
     * marker is queued while the island still holds the slot (by the slot's own transfer, or
     * by {@code markMainFallback} in EARLY_DONE), so it does not mean the island let go of
     * the tracker; only the session leaving EARLY_DONE/LATE_RUNNING does.
     * Caller owns the state.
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
     * The retained-disconnect shield. A physical disconnect is
     * retained until its {@link DeferredPhysicalDisconnect} body runs (vanilla's onDisconnect,
     * which removes the player). From the retention on vanilla publishes nothing more for the
     * player, so no Main or island path may publish, pair, schedule or hand over any self
     * tracker of it: the bound generation, a successor a cross-dimension move or a respawn
     * registered, before or after the late slot left the island. The one exception is the
     * bound tracker of a late slot the island still holds: that slot keeps its cadence and
     * closes it ({@link #disconnectRetainedBehindIslandLateLocked}). The shield is a property
     * of the listener-bound state, not a receipt: nothing installs it, so no tracker
     * generation, owner stamp or phase can fall out of step with it. The body's own removal
     * (once {@code deferredPhysicalDisconnect} is consumed) retires the tracker.
     * Caller owns the tracker, then the state.
     */
    static boolean retainedDisconnectShieldsLocked(PlayerState state,
                                                   IslandTrackedEntityAccess tracker) {
        if (tracker == null || !Thread.holdsLock(tracker) || !Thread.holdsLock(state)) {
            throw new IllegalStateException("A5 retained-disconnect shield without tracker -> state lock");
        }
        if (!physicalDisconnectRetainedLocked(state)) return false;
        PendingLate pending = state.pendingRealLate;
        return !(disconnectRetainedBehindIslandLateLocked(state)
                && state.trackingPublication.matches(tracker, pending.owner));
    }

    /**
     * A physical disconnect retained as a {@link DeferredPhysicalDisconnect} whose body has not
     * run yet: wherever the turn is, the player is disconnecting and its body will remove it.
     * Caller owns the state.
     */
    static boolean physicalDisconnectRetainedLocked(PlayerState state) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException("A5 retained-disconnect read without state lock");
        }
        return state.mainDisconnectPending
                && state.deferredPhysicalDisconnect != null;
    }

    /**
     * ReconfigurationDeparture: true while {@code listener}'s player is between the early and the
     * late half of an island turn (through any Main replay of that late half). Read-only.
     */
    static boolean lateHalfPending(ServerGamePacketListenerImpl listener) {
        if (!(listener instanceof AsyncIslandListenerAccess access)) return false;
        PlayerState state = access.fabrolia$asyncIslandPlayerState();
        if (state == null) return false;
        synchronized (state) {
            return state.pendingRealLate != null;
        }
    }

    /**
     * ReconfigurationDeparture (server stop): true while a physical disconnect of {@code listener}
     * is retained and its body has not run ({@link #physicalDisconnectRetainedLocked}). Read-only.
     */
    static boolean disconnectRetained(ServerGamePacketListenerImpl listener) {
        if (!(listener instanceof AsyncIslandListenerAccess access)) return false;
        PlayerState state = access.fabrolia$asyncIslandPlayerState();
        if (state == null) return false;
        synchronized (state) {
            return physicalDisconnectRetainedLocked(state);
        }
    }

    /**
     * ReconfigurationDeparture (server stop: physical Main, region runtime stopped, packet
     * ingress closed). Finishes {@code listener}'s own A5 work that the stopped runtime left in
     * the server queue, without running anything else queued there:
     * <ul>
     *   <li>while its turn is still handed to Main, its published closer lands first
     *       ({@code landEarly}, as {@code landSkipHandoffs} does on a tick); the queued copy then
     *       skips;</li>
     *   <li>its queued Main-ingress drain runs now; it replays the late half handed to Main (the
     *       owed listener tick), while queued play packets and owed entity ordinals retire as
     *       in any drain after the packet processor closed. The queued copy of the task finds
     *       itself no longer installed and returns;</li>
     *   <li>a physical disconnect retained behind that late half then runs its body; its
     *       published task, if any, finds the body claimed and returns.</li>
     * </ul>
     * The listener's own unentered chat commands that wait ahead of that late half move to just
     * behind it first ({@link #moveCommandsBehindLateHalfAtStopLocked}): only a command's own task
     * may consume its marker, and that task waits in the server queue, which the stop does not
     * pump. Vanilla runs a tick before a command sent during it, and runs a command still queued
     * at the stop only from the stop's save loop after the player was removed, or never. The
     * commands stay in the FIFO; the disconnect captures them as for any player, and their queued
     * tasks run them once if vanilla pumps the queue. When the ingress task already ran and
     * stopped at such a command, the drain it left closed for the command runs here instead.
     * A late half that still cannot close (nothing drains it, or a Nether transfer's marker or an
     * active entity ordinal holds the FIFO) stays open; the caller reports it.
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
        // Still handing the turn to Main: its published closer lands first, as on a tick
        // (landSkipHandoffs); it arms the ingress drain the late half's replay waits in.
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
            // The ingress task already ran and stopped at a moved command: the drain stays
            // closed for that command's task (mainIngressScheduled), with no task installed.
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

    /**
     * Physical Main, after a failure, when no worker is left ({@link ReconfigurationDeparture#forgetOpenTurns}).
     * A disconnect that waited for the end of the player's turn runs now.
     */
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
     * Stop settling, state lock: moves the listener's command markers that wait ahead of the
     * transferred late half {@code pending} to just behind its marker, in their order. Every other
     * entry keeps its place. Only while the turn is back on Main, no handler of the listener runs
     * and neither an entity ordinal nor a Nether transfer holds the FIFO (then the late half stays
     * open, as documented at {@link #settleOwnWorkAtStop}). Returns whether any moved.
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
        java.util.ArrayList<InboundPacket> commands = new java.util.ArrayList<>();
        java.util.ArrayList<InboundPacket> reordered = new java.util.ArrayList<>(state.mainIngress.size());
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

    /** ReconfigurationDeparture: true once a Main disconnect of {@code listener} was accepted. Read-only. */
    static boolean disconnectPending(ServerGamePacketListenerImpl listener) {
        if (!(listener instanceof AsyncIslandListenerAccess access)) return false;
        PlayerState state = access.fabrolia$asyncIslandPlayerState();
        return state != null && state.mainDisconnectPending;
    }

    /** Main must not enter the same tracker while an island/handoff owns it. */
    static boolean shouldDeferTrackingPublication(ServerPlayer player,
                                                   IslandRegistry.PIsland island) {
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

    /** Exact supported subclass classification; unknown subclasses remain main-owned. */
    static IslandPlayerTurnSession.PlayerKind classifyPlayer(ServerPlayer player) {
        Class<?> type = player.getClass();
        if (type == ServerPlayer.class) return IslandPlayerTurnSession.PlayerKind.REAL;
        if (CARPET_FAKE.equals(type.getName())) return IslandPlayerTurnSession.PlayerKind.CARPET;
        if (type == realPlayerTypeForTest) return IslandPlayerTurnSession.PlayerKind.REAL;
        return null;
    }

    /**
     * Unit fixtures only: mixins are not applied in unit tests, so a fixture player is a
     * ServerPlayer subclass carrying the mixin interfaces. Naming it here lets a test drive
     * the exact-real-player paths (Main tracking routes, topology reroutes). Always null in
     * a server.
     */
    private static volatile Class<?> realPlayerTypeForTest;

    static void classifyAsRealPlayerForTest(Class<? extends ServerPlayer> type) {
        realPlayerTypeForTest = type;
    }


    public static boolean isCarpetFake(ServerPlayer player) {
        return player != null && CARPET_FAKE.equals(player.getClass().getName());
    }

    /**
     * Region entity-ordinal admission. Returns false only when the established
     * per-player MAIN_SYNC path may execute this turn. Any older Main FIFO work keeps
     * the admission cut closed and the fallback body is published only after that FIFO.
     */
    public static boolean tryRunEarly(Region region, ServerPlayer player) {
        if (region == null || player == null || !(player.level() instanceof ServerLevel level)) {
            return false;
        }
        RegionizedServer rs = RegionScheduler.forLevel(level);
        IslandRegistry.PIsland island = region.domain == null ? null : region.domain.owner;
        IslandPlayerTurnSession.PlayerKind kind = classifyPlayer(player);
        if (kind != null && region.domain != null) {
            PlayerState state = state(player);
            // A packet at the unit head may have handed this tick's body to Main (a death, a mount).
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
        Optional<IslandPlayerTurnSession.EarlyPermit<InboundPacket>> reserved =
                Optional.empty();
        IslandTrackedEntityAccess playerTracker =
                IslandEntityTracking.currentPlayerTracker(player);
        if (playerTracker == null) {
            return markMainFallback(player, true, "no player tracker");
        }
        // Tracker publication always nests PlayerState (tracker -> state). Hold the
        // self tracker across owner installation so no sendChanges route can observe
        // a live A5 owner before that tracker has its exact island-tail cadence entry.
        synchronized (playerTracker) {
            if (IslandEntityTracking.currentLivePlayerTrackerLocked(
                    playerTracker, player)) {
                synchronized (state) {
                    if (sourceServedCurrentOrdinalLocked(state)) return true;
                    // Recheck the identity registry inside both ownership edges. A
                    // replaced/retired tracker declines this turn before owner CAS.
                    if (IslandEntityTracking.currentLivePlayerTrackerLocked(
                            playerTracker, player)) {
                        // Attach/reuse and the turn cutoff are one ownership edge. A
                        // decoded packet, internal mutation, or physical-Main lease
                        // published before this monitor edge is observed before this
                        // island body can reserve.
                        IslandPlayerTurnSession.OwnerStamp priorOwner =
                                state.session.view().owner();
                        owner = ensureOwner(state, player, player.connection, rs,
                                island, region.domain, kind);
                        if (owner != null) {
                            IslandEntityTracking.attachPlayerTrackerAtAdmissionLocked(
                                    playerTracker, player, state, rs, island, owner,
                                    priorOwner);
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
                    || (observed.ledger().hasTerminal()
                    && observed.ledger().lastTerminalToken() == token)) {
                return true;
            }
            return markMainFallback(player, true, "reservation refused");
        }
        IslandPlayerTurnSession.EarlyPermit<InboundPacket> permit = reserved.get();
        if (!stillCurrent(owner, player, rs, island, region.domain)) {
            Optional<IslandPlayerTurnSession.MainFallback<InboundPacket>> rollback =
                    state.session.tryMoveToMainFallback(permit);
            if (rollback.isEmpty()
                    || !state.session.cancelMainFallbackBeforeBody(rollback.get())) {
                ServerGamePacketListenerImpl sessionListener =
                        owner.listenerIdentity() instanceof ServerGamePacketListenerImpl game
                                ? game : null;
                synchronized (state) {
                    if (consumeExactTerminalPreBodyOrdinalLocked(
                            state, player, sessionListener)) {
                        return true;
                    }
                }
                throw new IllegalStateException(
                        "A5 stale early reservation could not restore its exact token");
            }
            return markMainFallback(player, true, "stale reservation");
        }

        runReservedTurn(new TurnContext(state, player, island, owner, permit, false), rs);
        return true;
    }

    /**
     * One reserved turn: its packets, then the player's entity body, unless it is a turn for packets
     * alone ({@link #replayHeadPackets}). A failure is terminal and leaves this method.
     */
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
            // PacketProcessor authentication requires both the exact owner turn and
            // the narrower per-envelope replay identity. The reserved FIFO runs
            // before the irreversible entity-body edge. Its first entered packet
            // body is separately terminal: it may be contained or hand the still-
            // owed entity body to Main, but the consumed prefix is never retried.
            enterTurn(context);
            turnInstalled = true;
            replayDisposition = replayReservedPackets(context);
            boolean terminalPreBodyCancellation = false;
            if (replayDisposition == ReplayDisposition.CONTINUE_ENTITY) {
                if (packetSessionChanged(context)) {
                    throw new IllegalStateException(
                            "A5 player session changed before early body");
                }
                synchronized (state) {
                    if (state.mainDisconnectPending) {
                        replayDisposition = ReplayDisposition.DISCONNECT;
                    } else if (explicitLifecycleMutationPending(state)) {
                        replayDisposition = ReplayDisposition.LIFECYCLE_HANDOFF;
                    } else if (!(context.packetsOnly ? state.session.completePacketTurn(permit)
                            : state.session.enterIslandBody(permit))) {
                        ServerGamePacketListenerImpl sessionListener =
                                owner.listenerIdentity()
                                        instanceof ServerGamePacketListenerImpl game
                                                ? game : null;
                        if (consumeExactTerminalPreBodyOrdinalLocked(
                                state, player, sessionListener)) {
                            terminalPreBodyCancellation = true;
                        } else {
                            throw new IllegalStateException(
                                    "A5 early body lost its exact reserved claim");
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
                    throw new IllegalStateException(
                            "A5 terminal pre-body cancellation lost its turn context");
                }
                leaveTurn();
                return;
            }
            if (bodyEntered) {
                if (!stillCurrent(owner, player, rs, context.island, domain)) {
                    throw new IllegalStateException(
                            "A5 player session changed before early body");
                }
                ParallelProcessor.tickEntityVanillaGuarded(rs.level, player, true);
                if (!context.serverPlayerTickEntered) requireSkippedByMod(player);
                complete = true;
            }
        } catch (Throwable thrown) {
            // TURN/session cleanup changes admission-visible ownership. Close the
            // global gate first so no peer can start after a partial packet/entity body.
            failure = publishFatalFailure(thrown);
        }
        try {
            if (turnInstalled) {
                if (TURN.get() != context) {
                    throw new IllegalStateException(
                            "A5 early turn context was replaced before cleanup");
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
                    } else if (!schedulePacketPrefixMainHandoffLocked(
                            state, player, permit)) {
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
                    // A packet for Main that arrived during the turn waits for its end.
                    schedulePendingMainIngressHandoff(state, player);
                } else if (owner.kind() == IslandPlayerTurnSession.PlayerKind.CARPET) {
                    completeCarpetCombinedSuccess(state, player, permit);
                } else {
                    publishRealEarlySuccess(new PendingLate(
                            state, player, player.connection, owner, permit), context.island);
                }
            } catch (Throwable completionFailure) {
                failure = publishFatalFailure(completionFailure);
            }
        }
        if (failure != null) {
            // Completion invariants can fail after the body returned. They select the
            // same first-wins W before exact permit containment and local admission cuts.
            failure = publishFatalFailure(failure);
            try {
                if (bodyEntered) {
                    state.session.containIslandFailure(permit);
                } else if (state.session.containIslandReplayFailure(permit)
                        != IslandPlayerTurnSession.AfterBodyResult
                        .CONTAINED_NO_MAIN_FALLBACK) {
                    IslandPlayerTurnSession.View view = state.session.view();
                    if (!view.ledger().hasTerminal()
                            || view.ledger().lastTerminalToken()
                            != permit.turnToken()) {
                        Optional<IslandPlayerTurnSession.MainFallback<InboundPacket>>
                                rollback = state.session.tryMoveToMainFallback(permit);
                        if (rollback.isEmpty()
                                || !state.session.cancelMainFallbackBeforeBody(
                                rollback.get())) {
                            throw new IllegalStateException(
                                    "A5 failed replay could not contain its exact claim");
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
            // The exact selected W escapes this invocation. No recovery handoff or
            // later player body may be published from the failure branch.
            FailStops.rethrow(publishFatalFailure(failure));
        }
    }

    /**
     * The entity body of an admitted turn returned without {@code ServerPlayer.tick}. Another mod can keep an
     * entity from ticking (NeoForge's {@code EntityTickEvent.Pre}, a hook in {@code tickNonPassenger}): vanilla then
     * leaves out this one body and goes on to the listener tick, and so does the island. Fabrolia's own reasons to
     * pass over an entity never hold for the player of an admitted turn.
     */
    private static void requireSkippedByMod(ServerPlayer player) {
        EntityTickLease lease = ((ParallelProcessor.TickGuard) player).fabrolia$tickLease();
        if (lease.isArrivalPending() || lease.get() != null) {
            throw new IllegalStateException("A5 turn of a player that is not free to tick");
        }
    }

    /** Caller holds state. Whether the head of the unit {@code token} cut this owner's packets. */
    private static boolean headCutLocked(PlayerState state, IslandPlayerTurnSession.OwnerStamp owner,
                                         long token) {
        return state.headOwner == owner && state.headToken == token;
    }

    /** One player's packets of a unit head, compared by the arrival of the oldest that is left. */
    private static final class HeadPackets implements Comparable<HeadPackets> {
        final PlayerState state;
        final IslandPlayerTurnSession.OwnerStamp owner;
        IslandPlayerTurnSession.PacketEnvelope<InboundPacket> next;

        HeadPackets(PlayerState state, IslandPlayerTurnSession.OwnerStamp owner) {
            this.state = state;
            this.owner = owner;
        }

        /** Moves on to the oldest queued packet; false when the cut leaves none. */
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
     * Vanilla's packet phase, at the head of {@code island}'s unit. Vanilla handles all queued packets in
     * the order they arrived, before it ticks anything: with the game time of the tick before, and ahead of
     * the functions, the scheduled ticks, the block events and every entity. So what a player throws,
     * drops, digs or steps on takes part in the whole tick.
     *
     * <p>The packets are cut once per unit; what arrives later waits for the next one, as in vanilla. A
     * packet stays queued for the player's entity turn ({@link #tryRunEarly}), and all behind it, when the
     * player cannot have a turn here or when Main has to run it.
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

    /** Null when the player rests elsewhere, has no packets, or its packets were cut before a held unit. */
    private static HeadPackets cutHeadPackets(PlayerState state, IslandRegistry.PIsland island, long token) {
        HeadPackets packets;
        synchronized (state) {
            IslandPlayerTurnSession.OwnerStamp owner = state.session.ownerInPhase(
                    phase -> phase == IslandPlayerTurnSession.Phase.ISLAND_READY);
            if (owner == null || owner.islandIdentity() != island || owner.domainIdentity() != island.domain
                    || headCutLocked(state, owner, token)) {
                return null;
            }
            state.headOwner = owner;
            state.headToken = token;
            state.headCutoff = state.session.lastPacketSequence();
            state.headOpenedAtMainLoop = false;
            packets = new HeadPackets(state, owner);
        }
        return packets.advance() ? packets : null;
    }

    /** One packet as a turn of its own. False when it stays queued, and with it the player's others. */
    private static boolean replayHeadPacket(HeadPackets packets, RegionizedServer rs,
                                            IslandRegistry.PIsland island, long token) {
        PlayerState state = packets.state;
        IslandPlayerTurnSession.OwnerStamp owner = packets.owner;
        ServerPlayer player = (ServerPlayer) owner.playerIdentity();
        if (!stillCurrent(owner, player, rs, island, island.domain)
                || rs.islandOwnerOfChunk(player.chunkPosition().pack()) != island
                || !eligible(player, rs.level, owner.kind())
                || AsyncIslandPacketPolicy.requiresMainInteraction(
                        packets.next.packet().packet(), player, island)) {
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
     * Rig fault injection ({@code regions debug softcutlate <player> [mode]}, only with
     * {@code -Dfabrolia.debugCommands=true}): the next island unit that queued this
     * player's late half mutates the player before the late slot, between its early
     * and its late half (the state of the 2026-11-19 production fail-stop).
     * <ul>
     *   <li>{@code worker}: same-level teleport in place on the island worker;</li>
     *   <li>{@code main}: the same teleport on fenced Main while this coordinator
     *       parks for a routed island body ({@link IslandCommands#routeFencedIslandBody});</li>
     *   <li>{@code mainfar}: a teleport 10000 blocks away on fenced Main;</li>
     *   <li>{@code mainisland}: a teleport to another player (another island) on fenced
     *       Main; like {@code mainfarslow} it then holds the open turn for 150 ms so the
     *       destination's pass meets the player first;</li>
     *   <li>{@code maindim}: a teleport into another dimension on fenced Main;</li>
     *   <li>{@code maindisconnect}: a kick of the player on fenced Main;</li>
     *   <li>{@code foreignfar}, {@code foreigndisconnect}: a far teleport or the
     *       disconnect body in a separate fenced Main task queued ahead of a no-op
     *       routed body (a foreign fence meeting the parked coordinator).</li>
     * </ul>
     */
    private record DebugSoftCut(ServerPlayer player, String mode) {}

    private static final java.util.concurrent.atomic.AtomicReference<DebugSoftCut>
            DEBUG_SOFT_CUT_BEFORE_LATE = new java.util.concurrent.atomic.AtomicReference<>();

    public static void armDebugSoftCutBeforeLate(ServerPlayer player, String mode) {
        Objects.requireNonNull(player, "player");
        if (!Set.of("worker", "main", "mainfar", "mainfarslow", "mainisland", "maindim",
                "maindisconnect",
                "foreignfar", "foreigndisconnect").contains(mode)) {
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
                    + "(debug injector)", mode, target.getScoreboardName(),
                    Thread.currentThread().getName());
            if (mode.equals("maindisconnect")) {
                target.connection.disconnect(
                        net.minecraft.network.chat.Component.literal("softcutlate"));
                return;
            }
            if (mode.equals("foreigndisconnect")) {
                target.connection.onDisconnect(new net.minecraft.network.DisconnectionDetails(
                        net.minecraft.network.chat.Component.literal("softcutlate")));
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
            net.minecraft.world.phys.Vec3 destination =
                    mode.equals("mainisland") && other != null
                            ? other.position()
                            : mode.startsWith("mainfar") || mode.equals("foreignfar")
                            ? target.position().add(10000.0, 0.0, 0.0)
                            : mode.equals("maindim")
                            ? new net.minecraft.world.phys.Vec3(0.5, 120.0, 0.5)
                            : target.position();
            target.teleport(new net.minecraft.world.level.portal.TeleportTransition(
                    destinationLevel, destination, net.minecraft.world.phys.Vec3.ZERO,
                    target.getYRot(), target.getXRot(), Set.of(),
                    net.minecraft.world.level.portal.TeleportTransition.DO_NOTHING));
        };
        if (mode.equals("worker")) {
            body.run();
            return;
        }
        RegionizedServer runtime = RegionScheduler.forLevel(target.level());
        if (mode.startsWith("foreign")) {
            // A Main task of its own, queued ahead of the routed body's drain: it takes
            // an ordinary all-island fence while this coordinator parks below.
            MinecraftServer server = target.level().getServer();
            server.execute(() -> {
                boolean took = IslandCommands.quiesceAllExcept(null);
                try {
                    body.run();
                } finally {
                    if (took) IslandCommands.releaseAllExcept();
                }
            });
            IslandCommands.routeFencedIslandBody(runtime, island,
                    "softcutlate " + mode, () -> {
                        // Keep the park open long enough for the queued Main task.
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
            // Hold the open turn so the destination's own pass (another island's unit,
            // Main's global pass) reaches the player before this island closes it.
            java.util.concurrent.locks.LockSupport.parkNanos(150_000_000L);
        }
    }

    /** Late real-player listener slot: after BEs, before final chunk snapshots. */
    public static void runLate(IslandRegistry.PIsland island) {
        if (island == null) return;
        if (DEBUG_SOFT_CUT_BEFORE_LATE.get() != null) runDebugSoftCutBeforeLate(island);
        // Polling and consuming one exact PendingLate token are a single admitted
        // vanilla obligation.  If a peer selects W first, the token stays queued;
        // if this body wins entry, its external permit observes any later peer W
        // before this loop may poll (and therefore start) the next listener tick.
        while (RegionScheduler.callSuccessBooleanIfHealthy(
                () -> runOneLateBody(island))) {
            // fixed point for the already-published late FIFO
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
                    // FIX11 c5 (item 2): the island runs a turn Main's wait had given up on.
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
                // The tracking snapshot let this turn's self tracker leave its admitted
                // cadence only because this slot was a Main transfer. A slot that would now
                // run the listener tick here has lost the proof its publication needs.
                throw failPendingLateBeforeListener(pending,
                        "A5 late slot left the Main transfer its tracking snapshot released",
                        "A5 released PendingLate containment rejected its exact permit");
            }
            if (lifecycleCut && !deathLateAuthority && !softLateAuthority
                    && !mainLateTransfer) {
                // Only the retained physical callback may wait behind an entered late slot.
                throw failPendingLateBeforeListener(pending,
                        "A5 lifecycle transition with a pending disconnect could not "
                                + "preserve the required listener tick",
                        "A5 disconnecting lifecycle cut could not close PendingLate");
            }
            if (mainLateTransfer) {
                // A lifecycle cut this island cannot serve, from a routed body on fenced
                // Main or another body of this unit: the player is off the island, in
                // another dimension or removed. The exact PendingLate is intact, so the
                // island closes its turn without a body and Main runs the listener tick.
                LOGGER.warn("A5 hands the owed listener tick of {} to Main after a {} "
                                + "lifecycle cut between its early and late half: {}",
                        pending.player.getScoreboardName(),
                        hardLifecycleCut ? "hard" : "soft", softCutLegs);
            }
            if (pending.owner.islandIdentity() != island || isCarpetFake(pending.player)) {
                throw failPendingLateBeforeListener(pending,
                        "A5 late entry targeted the wrong island/player kind",
                        "A5 wrong-owner PendingLate containment rejected its exact permit");
            }
            RegionizedServer rs = mainLateTransfer ? null
                    : RegionScheduler.forLevel(pending.player.level());
            boolean currentForLate = mainLateTransfer
                    // The live player may be anywhere; the immutable proof above is
                    // the whole authority this island still needs to close its turn.
                    || (deathLateAuthority
                    ? stillCurrentForDeathLate(pending.owner, pending.player,
                    pending.listener, rs, island, island.domain,
                    deathLateLifecycleEpoch)
                    : softLateAuthority
                    ? stillCurrent(pending.owner, pending.player, rs, island, island.domain,
                    softLateEpochAdvance)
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
                    // No island body: the turn closes through the ordinary handoff.
                    handOwedListenerTickToMain(pending);
                } else {
                    enterTurn(context);
                    // Keep the complete listener state machine on one owner. Splitting
                    // only tickPlayer left its ack/keepalive/throttler/idle tail running
                    // concurrently on physical Main and also lost tickPlayer's early-
                    // return semantics. Connection.tick skips this exact listener call
                    // while the session is island-owned; its transport/disconnect/flush
                    // shell remains on Main.
                    // Minecraft 26.2 listener.tick reaches ServerPlayer.doTick via
                    // tickPlayer; its Player.tick advances ItemCooldowns exactly once.
                    // Keep that clock here: adding a separate Main/island cooldown tick would
                    // either reconnect island cadence to Main or halve cooldowns.
                    MinecraftServer server = pending.player.level().getServer();
                    if (server == null) {
                        throw new IllegalStateException("A5 late listener lost its server");
                    }
                    int turnTick = server.getTickCount();
                    synchronized (pending.state) {
                        pending.state.lastIslandListenerServerTick = turnTick;
                        pending.state.lastIslandListenerPlayer = pending.player;
                    }
                    // Owner question 13: the connection loop's checks around the listener tick. The
                    // obligation of this tick is consumed either way.
                    tickListenerAsConnectionLoop(pending.state, pending.listener, turnTick, pending.unitL, () -> {
                        sendPredictedBlockCorrections(pending);
                        runUnderConnectionLoop(pending.listener, pending.listener::tick);
                    });
                    // doTick is this player's entity body; unlike the regional
                    // tickEntity path it has no outer departure-visibility closer.
                    // The queued transfer stays reserved, but source tracking must
                    // see the real live player after the completed physics body.
                    NetherPortalTransfers.completeTickLocalDeparture(pending.player);
                    if (!deathLateAuthority) {
                        // Packet replay may have applied a Lunge impulse before the
                        // early entity body. Vanilla publishes player motion only
                        // after listener.tick/doTick physics has consumed that impulse
                        // (including block friction). Keep the exact LATE_RUNNING
                        // permit live across this one self-tracker generation.
                        IslandEntityTracking.PostPhysicsResult publication =
                                IslandEntityTracking.publishPendingRealPlayerAfterPhysics(
                                        pending, island);
                        if (publication == IslandEntityTracking.PostPhysicsResult.INVALID) {
                            throw new IllegalStateException(
                                    "A5 post-physics player publication violated exact ownership");
                        }
                        postPhysicsHandoff = publication
                                == IslandEntityTracking.PostPhysicsResult.HANDOFF;
                    }
                }
            } catch (Throwable thrown) {
                // listener.tick and post-physics publication are entered simulation.
                // Select W before clearing TURN or touching the exact late permit.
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
                // Stop at the first failed late body. The enclosing island unit
                // performs only mandatory cleanup; this invocation already selected
                // and now rethrows the exact global W before another late stage.
                FailStops.rethrow(publishFatalFailure(failure));
            }
            return true;
    }

    static final LongAdder MAIN_LATE_TRANSFERS = new LongAdder();
    private static final boolean DEBUG_LATE_TRANSFER_LOG =
            Boolean.getBoolean("fabrolia.debugCommands");

    /**
     * Vanilla runs the listener tick once per server tick whatever the entity bodies
     * before it did to the player. When this island can no longer serve it, the tick
     * joins the listener's ordered Main ingress: it runs on Main after the handoff this
     * turn publishes, behind Main packets accepted earlier and with the Main claim of
     * wherever the player is then. The channel admission is still decided at the
     * source slot, and any distinct destination entity ordinals must follow the
     * old listener slot in the FIFO.
     */
    private static void handOwedListenerTickToMain(PendingLate pending) {
        ServerGamePacketListenerImpl listener = pending.listener;
        MinecraftServer server = listenerConnectionAccess(listener).fabrolia$getServer();
        int turnTick = server.getTickCount();
        ListenerTurnAdmission admission = beginListenerOutsideLoop(
                pending.state, listener, turnTick, pending.unitL);
        if (admission != ListenerTurnAdmission.SKIP) {
            // The actor's ACK moves to Main, not the right to read the source
            // island's blocks. Finish the journal before making the marker runnable.
            sendPredictedBlockCorrections(pending);
        }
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

    /** Reserve the old late slot ahead of any newly visited destination ordinals. */
    private static void queueTransferredLateLocked(PendingLate pending) {
        if (pending.mainListenerMarker != null) return;
        InboundPacket marker = InboundPacket.listenerTick(pending.listener,
                () -> replayTransferredLate(pending));
        enqueueMainIngressLocked(pending.state, pending.listener, marker);
        pending.mainListenerMarker = marker;
    }

    private static void replayTransferredLate(PendingLate pending) {
        PlayerState state = pending.state;
        ListenerTurnAdmission admission;
        synchronized (state) {
            admission = pending.mainListenerAdmission;
            if (state.pendingRealLate != pending || pending.mainListenerMarker == null
                    || admission == null) {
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
     * The late slot's decision for one queued PendingLate, read under its state lock.
     * {@link #runOneLateBody} takes it; the tracking snapshot that runs before the late
     * slot ({@code IslandEntityTracking.snapshotPendingRealPlayerTrackers}) asks the same
     * method, so the two cannot answer differently for the same state.
     */
    record LateSlotRoute(boolean immutableLateAuthority, boolean lifecycleCut,
                         boolean hardLifecycleCut, boolean deathLateAuthority,
                         long deathLateLifecycleEpoch, boolean softLateEpochAdvance,
                         boolean softLive, boolean onSourceIsland,
                         boolean softLateAuthority, boolean mainLateTransfer) {
    }

    /** Caller owns pending.state. Reads only; the late slot and the snapshot share it. */
    static LateSlotRoute lateSlotRouteLocked(PendingLate pending, IslandRegistry.PIsland island) {
        if (!Thread.holdsLock(pending.state)) {
            throw new IllegalStateException("A5 late-slot route without state lock");
        }
        boolean immutableLateAuthority = pending.state.pendingRealLate == pending
                && pendingRealPlayerBeforeLateInvariantLocked(pending, island);
        // A retained physical callback has not started teardown. It closes new
        // ordinals, not this already-entered turn's vanilla listener slot.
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
        // Another body of this island unit (or this player's own early body)
        // may run a same-level teleport, mount or dismount of this player after
        // its early half. That cut is soft: the listener tick it owes still runs
        // here, and the post-physics publication hands the player to Main.
        boolean softLateEpochAdvance = pending.state.auditedLifecycleMutationPending
                && !pending.state.hardLifecycleExitPending;
        boolean softCut = lifecycleCut && !hardLifecycleCut;
        boolean softLive = softCut
                && IslandEntityTracking.pendingRealPlayerSoftLateLiveLocked(pending, island);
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

    /** Pre-5: tracking snapshots that released a cut self tracker to a Main late transfer. */
    static final LongAdder LATE_TRACKING_RELEASES = new LongAdder();
    /**
     * Pre-5 (review finding 2, diagnosis): of those releases, the ones whose current self
     * tracker is a successor generation already attached to the releasing island's cadence
     * (a round trip back onto the source island between the halves). The island's flush skips
     * it and the transferred turn publishes nothing here, so its first publication waits for
     * Main's ownership.
     */
    static final LongAdder LATE_RELEASED_SUCCESSORS_ON_SOURCE = new LongAdder();
    /**
     * Pre-5 (review finding 1, diagnosis): Main-side tracking calls that found a physical
     * disconnect retained behind the island's entered late slot and left the self tracker
     * on that island (before the fix they detached it and published on Main). Counts calls,
     * not distinct disconnects.
     */
    static final LongAdder RETAINED_DISCONNECT_ISLAND_KEEPS = new LongAdder();
    /**
     * Diagnosis: tracking calls the retained-disconnect shield
     * ({@link #retainedDisconnectShieldsLocked}) stopped: a Main route, staging, scheduled
     * publication or reroute of a self tracker of a player whose retained disconnect body has
     * not run. Counts calls, not distinct disconnects.
     */
    static final LongAdder RETAINED_DISCONNECT_SHIELD_STOPS = new LongAdder();

    /**
     * Pre-5 (crash "real-player late publication lost its admitted cadence", run
     * f264-p4kick-dimnone-1): the tracking snapshot before the late slot found this turn's
     * self tracker outside its admitted cadence. That is consistent only when this
     * island's late slot will not publish the tracker: a lifecycle cut between the halves
     * that the slot hands to Main. A cross-dimension teleport by a Main body between the
     * halves (a command-block minecart's routed command) is one: removing the player from
     * the old level retires the bound tracker, and the new level registers its successor.
     * The release is recorded on the PendingLate; the late slot fail-stops if it would
     * then decide anything but the Main transfer.
     *
     * A Main transfer alone is not enough: a same-level soft handoff off the island is
     * also one, yet its tracker generation lives on and stays in its admitted cadence
     * until the transfer hands it on. So the
     * release also needs proof that the bound generation ended: a hard lifecycle cut, or
     * the binding's own retirement receipt for this owner. A broken cadence without that
     * proof stays a fail-stop. Caller owns the state (and the tracker, if there is one).
     */
    static boolean releaseTrackingToMainLateLocked(PendingLate pending,
                                                   IslandRegistry.PIsland island) {
        if (!Thread.holdsLock(pending.state)) {
            throw new IllegalStateException("A5 late tracking release without state lock");
        }
        LateSlotRoute route = lateSlotRouteLocked(pending, island);
        if (!route.mainLateTransfer()) return false;
        if (!route.hardLifecycleCut()
                && !pending.state.trackingPublication.retiredGeneration(pending.owner)) {
            return false;
        }
        if (!pending.trackingReleasedToMainLate) {
            pending.trackingReleasedToMainLate = true;
            LATE_TRACKING_RELEASES.increment();
        }
        return true;
    }

    /**
     * Whether an intact PendingLate closes on this island without a body and leaves
     * its listener tick to Main: a lifecycle cut that neither the death proof nor the
     * same-island soft proof covers. A broken PendingLate and a pending disconnect
     * keep the fail-stop.
     */
    static boolean mainLateTransfer(boolean immutableLateAuthority, boolean lifecycleCut,
                                    boolean deathLateAuthority, boolean softLateAuthority,
                                    boolean disconnectPending) {
        return immutableLateAuthority && lifecycleCut
                && !deathLateAuthority && !softLateAuthority && !disconnectPending;
    }

    static boolean transferredListenerTickOwed(boolean listenerGateCurrent,
                                               boolean disconnectPending,
                                               boolean listenerPlayerBound) {
        return listenerGateCurrent && !disconnectPending && listenerPlayerBound;
    }

    /** The name vanilla's connection loop logs under. */
    private static final org.slf4j.Logger CONNECTION_LOOP_LOGGER = org.slf4j.LoggerFactory.getLogger(
            net.minecraft.server.network.ServerConnectionListener.class);

    /**
     * Runs a player's listener tick, or a part of it that Main runs later, as vanilla's connection loop runs
     * it ({@code ServerConnectionListener.tick}): an ordinary exception of vanilla or of another mod is
     * logged and disconnects this player, and the server goes on. For a memory connection (the host of a
     * single-player world) vanilla crashes, so the exception stays fatal. So it does for a Carpet fake
     * player, whose tick runs in the entity tick.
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
            throw new net.minecraft.ReportedException(
                    net.minecraft.CrashReport.forThrowable(failure, "Ticking memory connection"));
        }
        CONNECTION_LOOP_LOGGER.warn("Failed to handle packet for {}",
                connection.getLoggableAddress(access.fabrolia$getServer().logIPs()), failure);
        net.minecraft.network.chat.Component reason =
                net.minecraft.network.chat.Component.literal("Internal server error");
        connection.send(new net.minecraft.network.protocol.common.ClientboundDisconnectPacket(reason),
                net.minecraft.network.PacketSendListener.thenRun(() -> connection.disconnect(reason)));
        connection.setReadOnly();
    }

    private enum ListenerTurnAdmission { UNCHECKED, OPEN, OPEN_AT_LOOP, SKIP }

    private static ServerCommonPacketListenerAccessor listenerConnectionAccess(
            ServerGamePacketListenerImpl listener) {
        return (ServerCommonPacketListenerAccessor) listener;
    }

    /**
     * Owner question 13: a listener tick outside vanilla's connection loop, with that loop's two
     * checks. A closed channel skips it (counted), as {@code ServerConnectionListener.tick} drops a
     * closed connection before {@code Connection.tick}. A channel that closed during it is dropped by
     * Main's loop of this tick, as {@code Connection.tick} does right after the listener tick. A
     * channel still open after it counts as open for this tick's loop
     * ({@link #connectedForConnectionTick}). Reads the connection itself: the listener's
     * {@code isAcceptingMessages} also refuses while it waits for the switch to configuration, and
     * the loop ticks it then.
     *
     * @return whether the listener tick ran
     */
    private static boolean tickListenerAsConnectionLoop(PlayerState state,
                                                        ServerGamePacketListenerImpl listener,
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
            if (mainRanListenerAheadLocked(state, unitL)) {
                MAIN_LISTENERS_AHEAD.increment();
                return ListenerTurnAdmission.SKIP;
            }
        }
        if (!CLOSED_LISTENER_SKIP) return ListenerTurnAdmission.UNCHECKED;
        Connection connection = listenerConnectionAccess(listener).fabrolia$getConnection();
        synchronized (state) {
            ServerPlayer player = listener.player;
            state.listenerTurnTick = turnTick;
            state.listenerTurnL = unitL;
            state.listenerTurnPlayer = player;
            boolean anchored = OrderIds.islandsOnMainClock();
            boolean latestOpen = state.loopOpenPlayer == player
                    && (anchored ? state.loopOpenL == unitL : state.loopOpenTick == turnTick);
            PendingLate pending = state.pendingRealLate;
            boolean retainedOpen = pending != null && pending.player == player
                    && pending.listener == listener && pending.unitL == unitL && pending.permit.openedAtMainLoop;
            // Consume either exact receipt even if the channel is still open. Do
            // not clear a newer Main observation while consuming a lagging turn.
            if (latestOpen) state.loopOpenPlayer = null;
            if (retainedOpen) pending.permit.openedAtMainLoop = false;
            if (connection.isConnected()) {
                // This turn supersedes an earlier open-after receipt, even if
                // both independent island turns fall within the same Main tick.
                state.connectedThroughPlayer = null;
                return ListenerTurnAdmission.OPEN;
            }
            if (latestOpen || retainedOpen) {
                CLOSED_LISTENER_AFTER_LOOP.increment();
                return ListenerTurnAdmission.OPEN_AT_LOOP;
            }
            CLOSED_LISTENER_SKIPS.increment();
            return ListenerTurnAdmission.SKIP;
        }
    }

    /** Listener ticks an island left out because Main's connection tick of that tick had run them. */
    static final LongAdder MAIN_LISTENERS_AHEAD = new LongAdder();

    /**
     * Whether the ticks of a player that changes between islands and Main are counted: it would stand still
     * after a ride or a teleport on an overloaded island. What a mount leaves out there and what a dismount
     * repeats make up for each other.
     */
    private static boolean keepsUpWithMain(long l) {
        return MainClock.tick() - l < MainClock.OVERLOAD_LAG;
    }

    /**
     * State lock, an island's unit: the player has had the tick of this unit. It comes from an island that is
     * ahead of this one, or Main ran the tick that a teleport owed it (its last entity ordinal) before this
     * island, a little behind, came to it.
     */
    private static boolean hasHadTheUnitsTickLocked(PlayerState state) {
        long l = IslandClock.contextTime();
        long had = Math.max(state.lastIslandTurnL, state.lastEntityOrdinalL);
        return l != NO_UNIT_TICK && l <= had && had <= MainClock.tick()
                && OrderIds.islandsOnMainClock() && keepsUpWithMain(l);
    }

    /**
     * State lock, an island's turn of {@code unitL}: Main's connection tick met this player before the
     * island admitted it (a respawn, a rider about to leave its vehicle) and ran the listener tick of
     * {@code unitL} itself. A connection has one listener tick per tick; an island that lags behind Main
     * leaves out one for each tick it lags.
     */
    static boolean mainRanListenerAheadLocked(PlayerState state, long unitL) {
        return state.mainListeners.contains(unitL) && OrderIds.islandsOnMainClock() && keepsUpWithMain(unitL);
    }

    /**
     * Physical Main right after a respawn. When Main's connection tick of this tick has already run, it
     * was the old player's, and the packet belongs to the next tick: vanilla handles it before that tick.
     * The new player, whom an island could still admit in this one, starts with the next.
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

    private static void finishListenerOutsideLoop(PlayerState state,
            ServerGamePacketListenerImpl listener, int turnTick, long unitL,
            ListenerTurnAdmission admission) {
        if (admission != ListenerTurnAdmission.OPEN) return;
        Connection connection = listenerConnectionAccess(listener).fabrolia$getConnection();
        synchronized (state) {
            if (!connection.isConnected()) {
                CLOSED_LISTENER_CLOSED_DURING.increment();
                return;
            }
            if (state.listenerTurnPlayer == listener.player
                    && (!OrderIds.islandsOnMainClock() || unitL == MainClock.tick())) {
                // The listener can span Main ticks; never mark the later tick open.
                state.connectedThroughTick = turnTick;
                state.connectedThroughPlayer = listener.player;
            }
        }
    }

    /**
     * Owner question 13, physical Main right before its connection loop of T: vanilla runs every
     * player's entity body of T before that loop drops a closed connection. A player whose channel
     * closed and whose island has not finished its unit of T is waited for (bounded by
     * {@link PlayerTickOrder#WAIT_NANOS}, counted), so that island runs its E of T and skips its
     * listener tick on the closed channel before the loop removes it. An island lagging by more than
     * {@link PlayerTickOrder#ACTIVE_TICKS} is not waited for (counted).
     */
    public static void awaitClosedPlayerTurns(MinecraftServer server) {
        if (!CLOSED_LISTENER_SKIP || server == null) return;
        long t = MainClock.tick();
        if (t == Long.MIN_VALUE) return;
        List<IslandRegistry.PIsland> islands = null;
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            ServerGamePacketListenerImpl listener = player.connection;
            if (listener == null || player.hasDisconnected()) continue;
            Connection connection = ((com.axalotl.fabrolia.common.mixin.network
                    .ServerCommonPacketListenerAccessor) listener).fabrolia$getConnection();
            if (connection.isConnected()) continue;
            PlayerState state = ((AsyncIslandListenerAccess) listener).fabrolia$asyncIslandPlayerState();
            IslandRegistry.PIsland island = state == null ? null : state.listedIsland;
            if (island == null || island.retired || island.logicalTick >= t) continue;
            if (island.logicalTick < t - PlayerTickOrder.ACTIVE_TICKS) {
                CLOSED_TURN_LAGGING.increment();
                continue;
            }
            if (islands == null) islands = new java.util.ArrayList<>(2);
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
            java.util.concurrent.locks.LockSupport.parkNanos(20_000L);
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
     * Owner question 13, physical Main, the {@code isConnected} checks of
     * {@code ServerConnectionListener.tick} and {@code Connection.tick}: a closed channel whose
     * listener tick of this server tick ran outside the loop on a channel still open after it counts
     * as open until the next tick. Its player then gets the entity body of the next tick and loses
     * that tick's listener tick, as in vanilla when the channel closes after the loop. A disconnect
     * already handled, or a player whose session already ends, is never kept.
     *
     * @param loop the loop's check (counted), not {@code Connection.tick}'s after the listener tick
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
            // The caller's wrapped check stays outside the monitor. Revalidate
            // only a positive loop check with the same non-blocking read as the
            // island: the effective Main check and its receipt then cannot
            // straddle an island decision to skip on a closed channel.
            if (connected && connection.isConnected()) {
                long l = MainClock.tick();
                boolean anchored = OrderIds.islandsOnMainClock();
                if (state.listenerTurnPlayer != player
                        || (anchored ? state.listenerTurnL != l : state.listenerTurnTick != tick)) {
                    if (anchored && state.loopOpenPlayer == player && state.loopOpenL != l) {
                        // Main may advance during E, before PendingLate exists. The same
                        // permit reaches L. Never authorize intervening unobserved ticks.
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

    /** Owner question 13 (diagnostic): classifies a closed connection Main's loop drops. */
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

    /**
     * EARLY_DONE already records an entered entity body.  A rejected late permit is
     * therefore a generation-fatal invariant, not a reason to contain locally and
     * continue the island.  Select its exact candidate before any admission-visible
     * cleanup, then merge cleanup only behind that already-selected W.
     */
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
            if (contained != IslandPlayerTurnSession.AfterBodyResult
                    .CONTAINED_NO_MAIN_FALLBACK) {
                throw new IllegalStateException(containmentMessage);
            }
        } catch (Throwable cleanup) {
            failure = publishFatalFailure(FailStops.mergeFailure(failure, cleanup));
        }
        return AsyncIslandPlayerTicks.<RuntimeException>rethrowAs(
                publishFatalFailure(failure));
    }

    /**
     * Carpet terminalization and its optional Main successor share one success-vs-W
     * cut.  The fallible server queue offer happens first while the exact permit is
     * still running; the cut performs only fixed terminal/metric/receipt writes.
     */
    private static void completeCarpetCombinedSuccess(
            PlayerState state, ServerPlayer player,
            IslandPlayerTurnSession.EarlyPermit<InboundPacket> permit) {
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
                        throw new IllegalStateException(
                                "Carpet combined A5 turn did not terminalize");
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
            throw AsyncIslandPlayerTicks.<RuntimeException>rethrowAs(
                    publishFatalFailure(failure));
        }
        if (receipt != null) receipt.runInlineIfNeeded();
    }

    /**
     * Same receipt cut for the real-player terminal plus its optional Main closer. A
     * post-physics close enters its Main handoff in this cut itself
     * ({@link #closeRealLateIntoMainHandoffLocked}); only the pending-ingress close
     * still offers a receipt that decides on Main.
     */
    private static void completeRealLateSuccess(
            PendingLate pending, boolean postPhysicsHandoff) {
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
                            throw new IllegalStateException(
                                    "A5 real-player late half did not terminalize");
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
            throw AsyncIslandPlayerTicks.<RuntimeException>rethrowAs(
                    publishFatalFailure(failure));
        }
        if (receipt != null) receipt.runInlineIfNeeded();
        if (disconnect != null) disconnect.publish();
    }

    static final LongAdder LATE_CLOSE_HANDOFFS = new LongAdder();

    /**
     * Pre-4 (P2 crash, run f264-p4h5-cutdc-2): the post-physics close of a real late
     * half (a transferred late slot, a death late slot, or a publication that lost its
     * owner) and the Main handoff it owes are one cut: one session CAS from the exact
     * LATE_RUNNING claim to MAIN_HANDOFF. The close used to terminalize to ISLAND_READY
     * with lifecycleInvalidated and leave MAIN_HANDOFF to a receipt in Main's task
     * queue. A topology rebuild runs inside Main's tick and its quiesce waits for this
     * very close (in the crash it had also run the routed teleport between the halves),
     * so it met that in-between state with no task poll in between, and the
     * topology-gap guard, which accepts a pending lifecycle mutation only together with
     * its Main handoff, failed stop. Every other path already publishes MAIN_HANDOFF in
     * the step that invalidates a quiescent session. The closer is offered before the
     * cut and runs on Main as every handoff closer does. Caller holds the state lock,
     * has the running late permit, and needs a handoff (terminalHandoffRequiredLocked):
     * with a pending Main disconnect that is only a retained physical disconnect behind
     * a transferred listener marker.
     */
    private static void closeRealLateIntoMainHandoffLocked(PendingLate pending) {
        PlayerState state = pending.state;
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException(
                    "A5 late-close handoff without PlayerState lock");
        }
        if (state.pendingRealLate != pending) {
            throw new IllegalStateException(
                    "A5 real-player late half did not terminalize");
        }
        IslandPlayerTurnSession.MainHandoff<InboundPacket> handoff =
                state.session.prepareRealLateMainHandoff(pending.permit).orElseThrow(() ->
                        new IllegalStateException(
                                "A5 real-player late half did not terminalize"));
        publishPreparedMainHandoffLocked(state, pending.player, handoff, false, () -> {
            recordRealLateTerminalLocked(pending, true);
            recordHandoffSourceLocked(pending);
        });
        LATE_CLOSE_HANDOFFS.increment();
        MainFallbackStats.HANDOFFS.increment("post-physics topology loss");
        if (pending.mainListenerMarker != null && OrderIds.islandsOnMainClock()) {
            // This listener tick already has its entity half. Land its closer
            // through the existing queued-listener path, not the owed-E path.
            state.handoffQueuedL = Math.max(state.handoffQueuedL, pending.unitL);
        }
    }

    /** Fixed terminal writes of a real late close; part of its success cut. */
    private static void recordRealLateTerminalLocked(
            PendingLate pending, boolean postPhysicsHandoff) {
        if (pending.mainListenerMarker == null) pending.state.pendingRealLate = null;
        REAL_LATE.increment();
        if (postPhysicsHandoff) {
            // This admission cut must become visible with the terminal
            // token, before the accepted Main closer is allowed to run.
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

    /** Caller holds the same monitor used by Netty ingress and owner admission. */
    private static boolean terminalHandoffRequiredLocked(
            PlayerState state, ServerPlayer player, boolean forcedPostPhysics) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException(
                    "A5 terminal handoff decision without PlayerState lock");
        }
        IslandPlayerTurnSession.View view = state.session.view();
        IslandPlayerTurnSession.OwnerStamp owner = view.owner();
        if (owner == null || owner.playerIdentity() != player
                || owner.listenerIdentity() != player.connection) {
            throw new IllegalStateException(
                    "A5 terminal handoff lost its exact player/listener owner");
        }
        if (state.mainDisconnectPending) {
            return state.deferredPhysicalDisconnect != null && state.pendingRealLate != null
                    && state.pendingRealLate.mainListenerMarker != null;
        }
        if (!forcedPostPhysics && netherOwnsQuarantinedSuffixLocked(state, player)) return false;
        return forcedPostPhysics || !state.mainIngress.isEmpty()
                || state.lifecycleInvalidated;
    }

    /** Offer the current-tick task before entering the scheduler success cut. */
    private static TurnHandoffReceipt prepareTurnHandoffLocked(
            PlayerState state, ServerPlayer player) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException(
                    "A5 terminal handoff offer without PlayerState lock");
        }
        MinecraftServer server = player.level().getServer();
        if (server == null) {
            throw new IllegalStateException("A5 terminal handoff lost its server");
        }
        TurnHandoffReceipt receipt = new TurnHandoffReceipt(server, state, player);
        receipt.preparePublication();
        return receipt;
    }

    /**
     * Immutable proof for the retained PendingLate FIFO head. Mutable
     * lifecycle/connection/level/removal state is deliberately excluded so a proven
     * hard exit can contain this exact token without masking token replacement.
     */
    static boolean pendingRealPlayerBeforeLateInvariantLocked(
            PendingLate pending, IslandRegistry.PIsland island) {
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

    /**
     * {@link ServerPlayer#die} keeps the exact player/listener/level identity but marks
     * the client unloaded before the ordinary connection listener slot. That one
     * vanilla stage is still owed. Every destructive/replacement hard exit fails this
     * proof and therefore cannot borrow the old island claim.
     */
    private static boolean pendingDeathLateAuthorityLocked(
            PendingLate pending, IslandRegistry.PIsland island) {
        if (!Thread.holdsLock(pending.state)) {
            throw new IllegalStateException("A5 death-late proof without state lock");
        }
        ServerPlayer player = pending.player;
        long lifecycle = ((PlayerTickPhaseStamp) player).fabrolia$playerLifecycleEpoch();
        return pending.state.hardLifecycleExitPending
                && !pending.state.mainDisconnectPending
                && pending.state.deathLateLifecycleEpoch == lifecycle
                && lifecycleEpochMatchesPendingAuthority(
                lifecycle, pending.owner.lifecycleEpoch(), true)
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
     * Whether a soft lifecycle cut published between this player's early and late half
     * keeps the owed listener tick on the source island. Vanilla runs that listener tick
     * once per server tick whatever the entity bodies before it did to the player; the
     * post-physics publication then hands the player to Main. A hard exit or a
     * player no longer on the source island needs a separate late transfer proof.
     *
     * @param softLive {@link IslandEntityTracking#pendingRealPlayerSoftLateLiveLocked}:
     *        live session on the source island; a strict lifecycle-epoch advance only
     *        for an audited soft mutation, otherwise the exact epoch
     */
    static boolean softLateAuthority(boolean immutableLateAuthority, boolean lifecycleCut,
                                     boolean hardLifecycleCut, boolean softLive,
                                     boolean onSourceIsland, boolean removed) {
        return immutableLateAuthority && lifecycleCut && !hardLifecycleCut
                && softLive && onSourceIsland && !removed;
    }

    /** The player's chunk still belongs to the island whose unit runs the late slot. */
    private static boolean onSourceIslandForLate(ServerPlayer player,
                                                 IslandRegistry.PIsland island) {
        if (!(player.level() instanceof ServerLevel level) || level != island.domainLevel()) {
            return false;
        }
        RegionizedServer rs = RegionScheduler.forLevel(level);
        return rs != null && rs.islandOwnerOfChunk(player.chunkPosition().pack()) == island;
    }

    /** Names every leg of a refused soft late cut; constant work, diagnosis only. */
    private static String softLateCutLegsLocked(PendingLate pending,
                                                IslandRegistry.PIsland island,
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

    /** Same-source death proof, intentionally bypassing only hasClientLoaded(). */
    private static boolean stillCurrentForDeathLate(
            IslandPlayerTurnSession.OwnerStamp owner,
            ServerPlayer player,
            ServerGamePacketListenerImpl listener,
            RegionizedServer rs,
            IslandRegistry.PIsland island,
            EpochDomain domain,
            long deathLateLifecycleEpoch) {
        long lifecycle = ((PlayerTickPhaseStamp) player).fabrolia$playerLifecycleEpoch();
        return rs != null
                && enabledForAsync(rs)
                && rs.level == player.level()
                && !island.retired
                && island.domain == domain
                && ownerFieldsMatch(owner, player, listener, island, domain,
                owner.lifecycleEpoch(), IslandPlayerTurnSession.PlayerKind.REAL)
                && lifecycleEpochMatchesPendingAuthority(
                lifecycle, owner.lifecycleEpoch(), true)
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
     * Sends every block state changed by this exact replay/session directly to
     * its actor before {@link ServerGamePacketListenerImpl#tick()} emits the
     * prediction ACK.  Polling (never {@code clear}) makes a producer either
     * part of this drain or a later one, and the exact owner stamp prevents a
     * respawn/transfer successor from inheriting stale corrections.
     */
    private static void sendPredictedBlockCorrections(PendingLate pending) {
        Set<Long> sent = null; // allocated only when a correction is owed
        PredictedBlockChange correction;
        while ((correction = pending.state.predictedBlockChanges.poll()) != null) {
            if (!correction.owner.matchesExactly(pending.owner)) continue;
            if (pending.listener.player != pending.player || pending.player.connection != pending.listener
                    || pending.player.level() != ((IslandRegistry.PIsland) pending.owner.islandIdentity()).level) {
                continue; // never send the old coordinates in a successor's world
            }
            if (sent == null) sent = new HashSet<>();
            if (!sent.add(correction.position)) continue;
            BlockPos pos = BlockPos.of(correction.position);
            pending.listener.send(new ClientboundBlockUpdatePacket(
                    pending.player.level(), pos));
        }
    }

    /** Called from ServerPlayer.tick's inherited wrapper to authenticate the exact body. */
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
     * Main runs this entity body without an ordinal of the player's ingress: with the vehicle that
     * carries the player, or in its global pass. A rider can leave the vehicle in that very body, which
     * then never reaches {@code ServerPlayer.tick}, and Main's connection tick meets a player an island
     * could admit. The island only runs a turn of that tick when its entity pass still reaches the player
     * behind the vehicle, as vanilla's loop then ticks it again; otherwise the listener tick left to the
     * island is Main's ({@link #queueListenerBehindMainBodyLocked}).
     *
     * <p>A player that mounts on a lagging island was still its own at the connection ticks Main is ahead
     * by. The vehicle brings the bodies of those ticks, and the listener tick left to the island follows
     * each of them on Main.
     */
    public static void noteMainEntityBody(ServerPlayer player) {
        if (!(player instanceof AsyncIslandPlayerAccess access) || !enabledForAsync()
                || physicalMain(player) != MinecraftThreadCheck.YES) return;
        PlayerState state = access.fabrolia$asyncIslandPlayerState();
        if (state == null) return;
        long routed = IslandClock.routedOwnerTick();
        synchronized (state) {
            if (state.activeMainEntityFallback != null && state.mainEntityFallbackAdmitted) return;
            long l = routed != -1L ? routed : unitOrMainTick();
            state.mainBodies.add(l);
            // The body Main owes for a turn the island cut brings the listener tick itself.
            if (state.cutTurn != null && state.cutTurn.l() == l) return;
            IslandPlayerTurnSession.Phase phase = state.session.view().phase();
            ServerGamePacketListenerImpl listener = player.connection;
            if (state.mainDisconnectPending || state.listenerGate != null && state.listenerGate != listener
                    || phase != IslandPlayerTurnSession.Phase.MAIN && !isMainHandoffPhase(phase)
                    || !keepsUpWithMain(l) || !takeIslandListenerLocked(state, listener, l)) return;
            enqueueMainIngressLocked(state, listener, InboundPacket.listenerTick(listener, state.islandListenerBody));
            // The entity pass of this unit can still reach a player that leaves the vehicle.
            state.mainListeners.add(l);
            VEHICLE_BODY_LISTENERS.increment();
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


    /** Exact supported player types whose vanilla callbacks may run on an island. */
    public static boolean supportsIslandPlayerType(ServerPlayer player) {
        return player != null && classifyPlayer(player) != null;
    }

    /**
     * A decoded interaction may mutate only the island already claimed by its
     * exact player turn. A false result is either benign client-selected input
     * outside that venue or an internal source-local ownership violation; the
     * handler wrapper distinguishes those cases before entering vanilla code.
     */
    public static boolean ownsPacketInteractionTarget(ServerPlayer player,
                                                       long chunkPos) {
        if (!inPacketReplay(player)) return false;
        TurnContext turn = TURN.get();
        RegionizedServer runtime = RegionScheduler.forLevel(player.level());
        if (turn == null || runtime == null || !runtime.asyncActive
                || turn.island.retired) return false;
        return runtime.islandOwnerOfChunk(chunkPos) == turn.island;
    }

    /**
     * Row-major chunks of the inclusive rectangle when {@code player}'s own
     * island turn is executing on this thread and its island owns every chunk,
     * each loaded as a full chunk; null otherwise. Reads of those chunks are
     * then exclusive to this turn, exactly like the chunks under the player
     * itself; an empty rectangle needs only the turn. Null never denies work:
     * the caller keeps its fenced Main route.
     */
    public static net.minecraft.world.level.chunk.LevelChunk[] turnOwnedLoadedChunks(
            ServerPlayer player, ServerLevel level,
            int minChunkX, int minChunkZ, int maxChunkX, int maxChunkZ) {
        TurnContext turn = TURN.get();
        if (turn == null || turn.player != player || player.level() != level) return null;
        RegionizedServer runtime = RegionScheduler.forLevel(level);
        if (runtime == null || runtime.level != level || !runtime.asyncActive
                || turn.island.retired) return null;
        int width = maxChunkX - minChunkX + 1;
        int height = maxChunkZ - minChunkZ + 1;
        if (width <= 0 || height <= 0) return new net.minecraft.world.level.chunk.LevelChunk[0];
        var source = level.getChunkSource();
        var chunks = new net.minecraft.world.level.chunk.LevelChunk[width * height];
        for (int chunkZ = minChunkZ, i = 0; chunkZ <= maxChunkZ; chunkZ++) {
            for (int chunkX = minChunkX; chunkX <= maxChunkX; chunkX++, i++) {
                if (runtime.islandOwnerOfChunk(net.minecraft.world.level.ChunkPos.pack(chunkX, chunkZ))
                        != turn.island
                        || (chunks[i] = source.getChunkNow(chunkX, chunkZ)) == null) {
                    return null;
                }
            }
        }
        return chunks;
    }

    /**
     * Journals a block changed by the exact packet currently replaying on an
     * island.  The world-wide ChunkHolder broadcast and this actor correction
     * serve different purposes: observers follow the island publication clock,
     * while the actor must receive its final authoritative state before the
     * listener emits the prediction sequence ACK.
     */
    public static void recordPredictedBlockChange(BlockPos pos) {
        if (pos == null) return;
        TurnContext replay = PACKET_REPLAY.get();
        if (replay == null || replay != TURN.get()
                || replay.owner.listenerIdentity() != replay.player.connection
                || replay.owner.kind() != IslandPlayerTurnSession.PlayerKind.REAL) {
            return;
        }
        replay.state.predictedBlockChanges.add(
                new PredictedBlockChange(pos.asLong(), replay.owner));
    }

    /** Network-thread MPSC publication; never blocks on the island or Main. */
    public static boolean enqueuePacket(Packet<?> packet, PacketListener listener) {
        if (!(listener instanceof ServerGamePacketListenerImpl game) || packet == null) {
            return false;
        }
        PlayerState state = ((AsyncIslandListenerAccess) game)
                .fabrolia$asyncIslandPlayerState();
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

            if (view.phase() == IslandPlayerTurnSession.Phase.DISCONNECTED
                    || state.mainDisconnectPending) {
                // channelRead0 may already have crossed Connection's read-only edge.
                // Once terminalization is published this retained listener gate owns
                // the stale packet.  It must neither escape into vanilla's Main queue
                // nor open a competing MAIN_HANDOFF behind the disconnect task.
                return true;
            }

            // Retaining a listener binding sequences older work, but does not itself
            // opt an OFF venue or an unsupported player subclass into packet routing.
            // Once those obligations drain, resume the exact vanilla PacketUtils path.
            // Decode admission reads published ownership only. The current level,
            // removal state and inventory belong to the owner that will replay it.
            if ((!enabledForAsync() || currentPlayer == null || classifyPlayer(currentPlayer) == null)
                    && view.phase() == IslandPlayerTurnSession.Phase.MAIN
                    && !hasOwnerAdmissionCutLocked(state)) {
                return false;
            }
            InboundPacket inbound = new InboundPacket(packet, listener);
            AsyncIslandPacketPolicy.Lane policy = hasInvalidBlockAckSequence(packet)
                    ? AsyncIslandPacketPolicy.Lane.MAIN_FIFO
                    : AsyncIslandPacketPolicy.classify(packet);

            // The old FIFO stays open only while this exact listener still points at
            // the old player. A respawn packet changes listener.player inside replay;
            // later decoded packets then belong to the successor and must wait in the
            // same listener-lifetime Main ingress lane, never in the old owner queue.
            boolean exactIslandOwner = owner != null
                    && owner.listenerIdentity() == listener
                    && owner.playerIdentity() == currentPlayer;
            boolean handingOff = state.lifecycleInvalidated
                    || isMainHandoffPhase(view.phase());
            boolean mayUseIslandFifo = !state.mainIngressScheduled
                    && state.mainIngress.isEmpty()
                    && !state.mainDisconnectPending
                    && policy == AsyncIslandPacketPolicy.Lane.ISLAND_FIFO
                    && exactIslandOwner
                    && (handingOff || state.eligible && enabledForAsync());
            if (mayUseIslandFifo
                    && state.session.enqueuePacket(owner, inbound).isPresent()) {
                PACKETS_QUEUED.increment();
                return true;
            }

            // Once a listener has participated in A5 it remains the sequencer across
            // MAIN_HANDOFF, MAIN_DRAINING, a temporary compatibility fallback and a
            // respawn/shadow successor. A single Main task drains this FIFO before a
            // new island attach is allowed, closing the old vanilla scheduling gap.
            if (policy == AsyncIslandPacketPolicy.Lane.MAIN_FIFO && owner != null
                    && !handingOff && view.phase() != IslandPlayerTurnSession.Phase.MAIN
                    && !state.mainIngressScheduled && state.mainIngress.isEmpty()) {
                // Diagnostics only: this packet is what moves an island-owned
                // session to Main (now, or at its running body's terminal edge).
                if (hasInvalidBlockAckSequence(packet)) {
                    MainFallbackStats.invalidAckPacket(packet);
                } else {
                    MainFallbackStats.mainLanePacket(packet);
                }
            }
            enqueueMainIngressLocked(state, game, inbound);
            // A MAIN_FIFO decision creates one ordered boundary, not a permanent
            // venue switch. If the old owner is quiescent, start its handoff now; if
            // a body is active, its terminal edge below starts it. Existing island
            // packets remain before this entry, while a later island-safe suffix is
            // handed back after the exact Main-required prefix commits.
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
     * {@link #enqueuePacket} for the second stage of a chat message or chat command
     * ({@code tryHandleChat}). Vanilla runs the first stage when the packet arrives and queues the
     * second on Main right then, ahead of every later packet of the connection. For a Main-owned
     * player the first stage runs on Main inside this listener's ingress handler, while the packets
     * that arrived after it already wait in the FIFO; appended, the second stage ran after them. A
     * dead player's command followed by its respawn then ran the respawn first, and the respawn's
     * wait for its spawn chunk pumped the command task into a second handler body ("A5 Main ingress
     * entered two handler bodies concurrently"). The second stage goes to the FIFO head instead, right
     * behind the packet being handled. Nothing goes ahead of a Nether transfer's marker: with a
     * reservation in place the second stage is appended (the command task then waits for the
     * handler, {@link #exactMainCommandMustWaitLocked}). Anywhere else this is {@link #enqueuePacket}.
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

    /**
     * Pure decoded-input validation, before any vanilla/mod handler can mutate.
     * Only the four destroy-family actions consume a PlayerAction sequence in
     * vanilla (ackBlockChangesUpTo throws on a negative one); the other actions
     * deliberately ignore that field.
     */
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

    /** Start an ordered packet-policy or lifecycle handoff after body terminalization. */
    private static void schedulePendingMainIngressHandoff(PlayerState state,
                                                           ServerPlayer player) {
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

    /**
     * Physical-Main ownership edge for the complete play-listener state machine.
     * Binding and lease admission share the same monitor as {@link #ensureOwner}; a
     * negative island observation therefore cannot race into a duplicate Main body.
     */
    public static void runMainListenerTick(ServerGamePacketListenerImpl listener, Runnable tick) {
        Objects.requireNonNull(tick, "tick");
        // Queued for later, the tick is outside vanilla's connection loop. Run here, it is inside: an
        // exception vanilla's loop handles leaves the lease and the claim first and then reaches it.
        Runnable body = () -> runUnderConnectionLoop(listener, tick);
        VanillaOutcome<Void> outcome = new VanillaOutcome<>();
        MainExecutionLease lease = beginMainListenerTick(listener, body);
        if (!lease.runOriginal || listener == null || listener.player == null
                || physicalMain(listener.player) != MinecraftThreadCheck.YES) {
            lease.execute(() -> outcome.run(tick));
            outcome.get();
            return;
        }
        // Even OFF intent may leave a committed autonomous owner. The spatial
        // claim is independent of player-actor enablement and a retained A5 lease.
        lease.execute(() -> {
            ServerPlayer player = listener.player;
            long lifecycle = player instanceof PlayerTickPhaseStamp stamp
                    ? stamp.fabrolia$playerLifecycleEpoch() : 0L;
            // doTick closes a menu left in another island: PlayerRemoteState. The claim
            // follows the player into another level (runListenerTickWithMainClaim).
            RegionScheduler.runListenerTickWithMainClaim(player, () -> {
                if (cancelDirectMainListenerTick(
                        lease.state, listener, player, lifecycle, body)) return;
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
     * A claim wait may pump a lifecycle command before this direct L enters. It may also let a
     * Nether transfer capture the player (a lent ridden-tree tick through a portal); the transfer's
     * marker then heads the player's Main ingress, and a worker moves the player to the other level
     * before the transfer's Main tail runs. The listener tick is queued behind that marker, as
     * {@link #beginMainListenerTick} queues it for a player already captured at the connection tick:
     * it runs once the tail ran, in the player's new level, and never against a half-moved player.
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
                    || ((AsyncIslandListenerAccess) listener)
                    .fabrolia$asyncIslandPlayerState() != state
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
                // The owed direct callback never entered. A later Connection tick
                // obtains the successor's own lease and spatial claim.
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

    private static MainExecutionLease beginMainListenerTick(
            ServerGamePacketListenerImpl listener, Runnable body) {
        if (listener == null) {
            return new MainExecutionLease(null, true);
        }
        ServerPlayer player = listener.player;
        if (player == null || physicalMain(player) != MinecraftThreadCheck.YES) {
            return new MainExecutionLease(null, true);
        }
        PlayerState state = ((AsyncIslandListenerAccess) listener)
                .fabrolia$asyncIslandPlayerState();
        if (state == null) {
            if (!RegionScheduler.isActive() || !(player instanceof AsyncIslandPlayerAccess)) {
                return new MainExecutionLease(null, true);
            }
            // A portal captured inside the original body must observe this lease,
            // even when player simulation is OFF or this subclass is Main-only.
            state = bindListenerIdentity(listener);
        }
        if (state == null) throw new IllegalStateException(
                "A5 could not publish the Main listener gate");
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
                // A normal Connection loop stops before this point once the channel
                // closes.  Keep the ownership boundary fail-closed for exceptional
                // teardown paths which terminalized the A5 session first but left the
                // transport briefly observable as connected.
                if (isMainHandoffPhase(phase) && !state.mainDisconnectPending
                        && state.owedHandoffListenerL != Long.MIN_VALUE
                        && state.owedHandoffListenerL == MainClock.tick()) {
                    // FIX11 c3: the lifecycle handoff owes this tick's listener body; it runs
                    // on Main behind the owed E once the handoff completes.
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
                        // FIX11 c4 (item 2): the player's island found it in this handoff and already
                        // queued its entity body of t on Main: the listener tick of t runs right
                        // behind it, and Main lands the handoff at its post-tick boundary of t.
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
                    // The source's retained late slot is for another tick. The
                    // destination's fallback E still needs this loop's listener.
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
                // The island late slot may complete and hand ownership back before
                // this physical tick reaches Connection.tick.  The phase is MAIN at
                // that point, but running the complete listener again would duplicate
                // tickPlayer/doTick.  Suppress precisely that same-tick transition.
                if (ClockTrace.ENABLED) ClockTrace.listener(player, "dupSameTick", String.valueOf(phase));
                return new MainExecutionLease(state, false);
            }
            if (phase == IslandPlayerTurnSession.Phase.MAIN
                    && !state.mainIngressScheduled
                    && !state.mainIngress.isEmpty()) {
                // A released island-safe suffix normally reattaches from the next
                // region ordinal. If A5 was toggled OFF, topology disappeared, or
                // compatibility changed before that ordinal, physical Main is the
                // guaranteed liveness observer and arms the exact same head instead.
                armMainIngressIfRequiredLocked(state, listener);
            }
            if (hasOwnerAdmissionCutLocked(state)) {
                // FIX11 c4 (item 2): a handoff that owes this tick's listener body (a routed tp or
                // kill before the player's turn) queues it here too: the landing before this
                // connection tick may already have run the handoff and its owed E, which leaves the
                // ingress empty, and skipping then lost the player's doTick of the tick.
                boolean owedListener = state.owedHandoffListenerL != Long.MIN_VALUE
                        && state.owedHandoffListenerL == MainClock.tick();
                if (phase == IslandPlayerTurnSession.Phase.MAIN
                        && (owedListener
                        || (state.mainEntityFallbackPending || !state.mainIngress.isEmpty())
                        && !islandPrefixHeadMayResumeLocked(
                                state, listener, player, state.session.view()))) {
                    // Preserve this physical tick's listener obligation at the
                    // same FIFO boundary as packets and entity ordinals. Dropping
                    // it stalls doTick/use-item progress for mounted Main players.
                    enqueueMainIngressLocked(state, listener, InboundPacket.listenerTick(listener, body));
                    state.mainListeners.add(MainClock.tick());
                    if (state.owedHandoffListenerL == MainClock.tick()) {
                        // FIX11 c3: the owed listener tick is this queued one.
                        state.owedHandoffListenerL = Long.MIN_VALUE;
                        HANDOFF_OWED_LISTENERS.increment();
                    }
                    MAIN_LISTENER_QUEUED.increment();
                    if (ClockTrace.ENABLED) ClockTrace.listener(player, "cutQueued", String.valueOf(phase));
                } else {
                    // FIX11 c4 (item 2): the island is to resume the player's prefix and run its
                    // turn; if it falls back to a Main entity body instead (its admission can meet
                    // Main's ingress drain), that body carries this listener tick.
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
                        // MAIN is only the quiescent publication state between owners. An
                        // eligible exact player is about to be admitted by its autonomous
                        // island; letting Connection.tick run first would give this wall tick
                        // one Main listener body and one later island listener body.
                        // FIX11 26.4 (item 2): noted like a cut skip. The island may not admit the
                        // player after all (its turn of T falls back to a Main entity body); c5
                        // then lost the player's doTick of T (f264-d2t-f11_player_lN-r2: two
                        // doTicks lost after a dimension change). The note keeps it: the island's
                        // turn, its Main fallback body, or the landing after Main's tick runs it.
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

    /** State lock: Main runs this connection tick's listener body itself (the plain Main path). */
    private static MainExecutionLease runMainListenerLeaseLocked(
            PlayerState state, ServerPlayer player, IslandPlayerTurnSession.Phase phase) {
        state.lastIslandListenerPlayer = null;
        if (state.mainExecutionLeases == Integer.MAX_VALUE) {
            throw new IllegalStateException("A5 Main execution lease count exhausted");
        }
        if (state.owedHandoffListenerL != Long.MIN_VALUE) {
            // FIX11 c3: the owed listener tick runs now, in its own tick.
            if (state.owedHandoffListenerL == MainClock.tick()) HANDOFF_OWED_LISTENERS.increment();
            state.owedHandoffListenerL = Long.MIN_VALUE;
        }
        state.mainExecutionLeases++;
        if (ClockTrace.ENABLED) ClockTrace.listener(player, "run", String.valueOf(phase));
        return new MainExecutionLease(state, true);
    }

    /**
     * Physical Main at its connection tick of T, state lock, for a Main-phase player whose chunk's
     * island is about to admit it (the venue skip): true when the listener tick of T is left to that
     * island (noted, {@link #noteConnSkipLocked}, unless the island already ran the player's turn of
     * T), false when Main runs it now.
     *
     * <p>FIX11 26.4 owner question 12: Main runs it now when Main already ran the player's entity body
     * of T. That happens at the first tick after a login into an island chunk: the island met the new
     * player while Main's ingress still held its login packets, refused the admission and queued the
     * entity body of T on Main ({@code markMainFallback}), and Main ran it at its connection edge,
     * before this listener tick. The island's unit of T has decided without the player, so it neither
     * runs the turn nor queues another body that could carry the noted listener tick, and the landing
     * dropped it ({@code d12SkipLost}). Running it now keeps vanilla's order: the entity body of T, then
     * the doTick of T. An entity body of T still queued cannot reach this point: a non-empty ingress
     * is an admission cut, handled before the venue.
     */
    static boolean venueListenerSkipLocked(PlayerState state, ServerGamePacketListenerImpl listener,
                                           Runnable body, IslandPlayerTurnSession.Phase phase) {
        long t = MainClock.tick();
        if (state.lastIslandTurnL == t) return true;
        if (mainHasEntityBodyOfTickLocked(state, t)) {
            VENUE_MAIN_BODY_LISTENERS.increment();
            if (state.owedMainEntityOrdinals == 0 && state.mainIngress.isEmpty()) return false;
            // Not reached past the admission cut (a queued body is a non-empty ingress); kept exact:
            // the listener tick of T runs right behind the queued entity body of T.
            enqueueMainIngressLocked(state, listener, InboundPacket.listenerTick(listener, body));
            return true;
        }
        VENUE_LISTENER_SKIPS.increment();
        noteConnSkipLocked(state, listener, body, phase);
        return true;
    }

    /**
     * Physical Main at its connection tick of T, state lock, for a Main-phase player behind an
     * owner-admission cut whose island may resume the player's packet prefix and run its turn (the
     * cut skip): the listener tick of T is left to that island and noted ({@link #noteConnSkipLocked}),
     * unless the island already ran the player's turn of T. Returns true when it was queued on Main
     * instead.
     *
     * <p>FIX11 26.4 owner question 12, as in {@link #venueListenerSkipLocked}: when Main already ran or
     * queued the player's entity body of T, the island cannot run the turn of T, so the note would be
     * dropped at the landing ({@code f264-b32j3-f11_join-r2}: the first tick after a login, through
     * this branch). The listener tick of T is queued on Main, behind that body and behind the packets
     * the cut holds, as the cut branch queues it for any Main-owned body.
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

    /**
     * FIX11 26.4 owner question 12, state lock: Main ran or queued this player's entity body of tick
     * {@code t} (Main's tick, islands on Main's clock). Its island then does not run the player's turn
     * of {@code t}: one venue runs a player's entity body of a tick.
     */
    private static boolean mainHasEntityBodyOfTickLocked(PlayerState state, long t) {
        return t != Long.MIN_VALUE && OrderIds.islandsOnMainClock() && state.lastEntityOrdinalL == t;
    }

    private static void replayMainListenerTick(PlayerState state,
                                               ServerGamePacketListenerImpl listener,
                                               Runnable body) {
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
        // Respawn retains the listener but replaces its player. Claim the current
        // receiver, never the predecessor sampled when this L was enqueued. The claim
        // follows the player into another level (runListenerTickWithMainClaim).
        lease.execute(() -> RegionScheduler.runListenerTickWithMainClaim(player, () -> {
            synchronized (state) {
                // Main claim waits may pump a routed disconnect. The queue clear
                // cannot cancel this already-polled, still-unentered L itself.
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
    }

    /**
     * {@code claimed}: the body is entered once, by its published task or by the server stop's
     * settling ({@link #settleOwnWorkAtStop}); the other one finds it taken and returns.
     */
    private record DeferredPhysicalDisconnect(PlayerState state, ServerGamePacketListenerImpl listener,
                                               MinecraftServer server, Runnable body,
                                               java.util.concurrent.atomic.AtomicBoolean claimed) {
        DeferredPhysicalDisconnect(PlayerState state, ServerGamePacketListenerImpl listener,
                                   MinecraftServer server, Runnable body) {
            this(state, listener, server, body, new java.util.concurrent.atomic.AtomicBoolean());
        }

        void publish() {
            RegionScheduler.runSuccessBodyIfHealthy(() -> server.schedule(new TickTask(
                    server.getTickCount(), this::runOnce)));
        }

        /** Physical Main: the retained body, unless the other path entered it already. */
        void runOnce() {
            if (!claimed.compareAndSet(false, true)) return;
            runFailStopMainTask(() -> runPhysicalMainDisconnect(listener, server, body, this));
        }
    }

    /**
     * Marks a vanilla physical-Main disconnect before its blocking teardown runs.
     * The lifecycle wrappers then quiesce an attached island without publishing a
     * competing handoff; {@link MainDisconnectScope#close()} performs the one terminal
     * state transition after vanilla has removed/replaced the player.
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

        // Vanilla serializes the complete disconnect body against entity ticking.
        // Establish that same cut before publishing mainDisconnectPending: publishing
        // first would let a worker enter the gap before PlayerList.remove takes its
        // later lifecycle fence. An ordinary claim waits through runLate; a routed
        // fence may instead own a parked unit with an outstanding late slot.
        boolean asyncLive = IslandCommands.requiresMainFence();
        boolean tookFence = asyncLive && IslandCommands.quiesceAllExcept(null);
        // Diagnostics only: count the all-island fence this disconnect took.
        if (tookFence) MainFallbackStats.FENCES.increment("player disconnect");
        if (asyncLive && !tookFence && !IslandCommands.fenceWindowHeld()) {
            throw new IllegalStateException(
                    "A5 physical-Main disconnect could not establish its Main fence");
        }
        scope.releaseGlobalFence = tookFence;

        try {
            // A pearl that landed before its owner's connection closed has moved it: the logout saves the new place.
            if (listener.player instanceof com.axalotl.fabrolia.common.parallelised.utils.PearlOwnerSessionAccess owner)
                owner.fabrolia$pearlLandings().settle();
            synchronized (state) {
                ServerPlayer player = listener.player;
                if (access.fabrolia$asyncIslandPlayerState() != state
                        || player == null || player.connection != listener
                        || state.listenerGate != null && state.listenerGate != listener) {
                    throw new IllegalStateException(
                            "A5 physical-Main disconnect crossed listener identity");
                }
                state.listenerGate = listener;
                IslandPlayerTurnSession.View view = state.session.view();
                IslandPlayerTurnSession.Phase phase = view.phase();
                if (phase == IslandPlayerTurnSession.Phase.DISCONNECTED) {
                    if (!isExactCleanTerminalDisconnectLocked(
                            state, player, listener)) {
                        throw new IllegalStateException(
                                "A5 physical-Main disconnect observed an unauthenticated "
                                        + "terminal session");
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
                    // Vanilla's connection shell will not invoke onDisconnect a
                    // second time, even when we retained the first invocation.
                    // A direct/modded duplicate cannot enter ahead of that receipt.
                    scope.skipBody = true;
                    return scope;
                } else if (pending != null) {
                    IslandRegistry.PIsland source = (IslandRegistry.PIsland) pending.owner.islandIdentity();
                    boolean parked = entered && pending.matchesSourceOwnerLocked(source)
                            && (state.session.isAwaitingRealLate(pending.permit)
                                || state.session.isRunningRealLate(pending.permit))
                            && (source.claimHolder instanceof RegionWorkerThread
                                && IslandCommands.mainFenceOwns(source)
                                || source.riddenLend instanceof java.util.concurrent.atomic.AtomicInteger lend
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
                    throw new IllegalStateException(
                            "A5 physical-Main disconnect crossed entered player phase "
                                    + phase);
                }
                if (state.terminalDisconnectListener != null
                        || state.terminalDisconnectPlayer != null) {
                    throw new IllegalStateException(
                            "A5 live listener retained a terminal disconnect receipt");
                }
                if (state.mainDisconnectPending) {
                    if (deferred == null) {
                        throw new IllegalStateException(
                                "A5 physical-Main disconnect was armed twice");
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
            ServerGamePacketListenerImpl listener, MinecraftServer server,
            Runnable disconnect) {
        runPhysicalMainDisconnect(listener, server, disconnect, null);
    }

    private static void runPhysicalMainDisconnect(ServerGamePacketListenerImpl listener,
            MinecraftServer server, Runnable disconnect, DeferredPhysicalDisconnect deferred) {
        Objects.requireNonNull(disconnect, "disconnect");
        if (server == null
                || !RegionalPlayerEntityTicksV2.isPhysicalServerThread(server)) {
            throw new IllegalStateException(
                    "A5 physical disconnect body missed physical Main");
        }
        if (NetherPortalPlayerAccess.deferDisconnect(listener,
                () -> runPhysicalMainDisconnect(listener, server, disconnect, deferred))) return;
        if (deferred == null) noteDisconnectAfterIslandListener(listener, server);
        MainDisconnectScope scope = beginPhysicalMainDisconnect(listener, server, disconnect, deferred);
        scope.execute(disconnect);
    }

    /**
     * Physical Main under the disconnect's fence, before vanilla's disconnect body: the routed mutations
     * that were accepted before the disconnect. Carpet runs each {@code /player} command at once, so
     * {@code /player Bot dropStack all} drops the items although {@code /kill Bot} comes in the same tick;
     * here the command waits in the player's ingress, which ends with the connection. While the disconnect
     * is pending no further one is accepted ({@link #offerRoutedMutation}).
     */
    private static void runRoutedBeforeDisconnect(
            PlayerState state, ServerGamePacketListenerImpl listener) {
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

    /** State lock: takes the oldest routed mutation out of the ingress, past the packets in front of it. */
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

    /** Owner question 13 (diagnostic): see {@link #DISCONNECTS_AFTER_ISLAND_LISTENER}. */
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

    private static void finishPhysicalMainDisconnect(
            PlayerState state, ServerGamePacketListenerImpl listener) {
        synchronized (state) {
            try {
                if (state.listenerGate != listener) {
                    throw new IllegalStateException(
                            "A5 physical-Main disconnect lost its listener gate");
                }
                if (!state.mainDisconnectPending) {
                    if (isExactCleanTerminalDisconnectLocked(
                            state, listener.player, listener)) {
                        return;
                    }
                    throw new IllegalStateException(
                            "A5 physical-Main disconnect lost its pending receipt");
                }
                if (!terminalizeMainListenerLocked(state, listener)) {
                    // A previously-published handoff closer already owns the only legal
                    // MAIN_HANDOFF -> MAIN edge. It observes mainDisconnectPending and
                    // performs terminalization before exposing the listener again.
                    IslandPlayerTurnSession.Phase phase = state.session.view().phase();
                    if (!isMainHandoffPhase(phase)) {
                        throw new IllegalStateException(
                                "A5 physical-Main disconnect could not terminalize phase "
                                        + phase);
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
            throw new IllegalStateException(
                    "A5 listener terminalization without state lock");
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
            if (isExactCleanTerminalDisconnectLocked(
                    state, terminalPlayer, listener)) {
                return true;
            }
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
            throw new IllegalStateException(
                    "A5 listener terminalization rejected phase " + view.phase());
        }
        int lostRouted = state.routedIngressCount;
        if (lostRouted != 0) {
            FAILURES.add(lostRouted);
            LOGGER.error("A5 disconnect terminalized {} accepted routed player "
                            + "mutation(s) before commit", lostRouted);
        }
        verifyMainEntityOrdinalAccountingLocked(state);
        if (state.lateSkips != null && !state.lateSkips.isEmpty()) {
            // FIX11 c5 (item 2): kept listener ticks of a player who left close the ledger here.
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
            throw new IllegalStateException(
                    "A5 listener terminalization reused a command receipt FIFO");
        }
        for (InboundPacket inbound : state.mainIngress) {
            if (!AsyncIslandPacketContinuations
                    .isMainCommandPacket(inbound.packet())) {
                continue;
            }
            if (inbound.entityOrdinal() || inbound.isRoutedMutation()
                    || inbound.listener() != listener) {
                throw new IllegalStateException(
                        "A5 terminal Main command capture found a corrupt marker");
            }
            state.terminalMainCommands.addLast(inbound.packet());
        }
        state.mainIngress.clear();
        state.mainInteractionPacket = null;
        while (state.predictedBlockChanges.poll() != null) {
            // Terminal listener generation: corrections are stale-owned drops.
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
        if (!isExactCleanTerminalDisconnectLocked(
                state, terminalPlayer, listener)) {
            throw new IllegalStateException(
                    "A5 listener terminalization did not publish its exact clean receipt");
        }
        scheduleFirstDeferredMainCommand(state, listener);
        if (lostRouted != 0) throw new AcceptedRoutedMutationLoss(lostRouted);
        return true;
    }

    /**
     * Exact receipt for a listener generation whose disconnect terminalization and
     * entity-ordinal cleanup both committed. This predicate is used only before an
     * entity body enters: it cannot turn EARLY_RUNNING (or any other entered body)
     * into success, and a broad pending/removed observation is never sufficient.
     */
    private static boolean isExactCleanTerminalDisconnectLocked(
            PlayerState state, ServerPlayer player,
            ServerGamePacketListenerImpl listener) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException(
                    "A5 terminal disconnect receipt checked without state lock");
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
        if (state.netherReservation != null) {
            throw new IllegalStateException("Nether player already reserved");
        }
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
            throw new IllegalStateException(
                    "A5 pending disconnect receipt checked without state lock");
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
            PlayerState state, ServerPlayer player,
            ServerGamePacketListenerImpl listener) {
        if (!isExactCleanTerminalDisconnectLocked(state, player, listener)) {
            return false;
        }
        TERMINAL_PRE_BODY_CANCELLATIONS.increment();
        return true;
    }

    /**
     * Publishes one optional-mod player mutation to the listener-lifetime serial
     * mailbox. For every exact A5-supported player, an enabled A5 runtime owns the
     * decision completely: the caller must not perform a negative observation and
     * then mutate inline. Mutations intentionally use the same ordered physical-Main
     * prefix as decoded MAIN packets. This costs one compatibility handoff on a rare
     * command, but makes action-pack writes, lifecycle changes and packet callbacks
     * one total listener order without dragging a later island-safe suffix to Main.
     *
     * @return false only when the player class is outside the audited exact envelope,
     *         or A5 is inactive and this listener has no older A5 obligation left;
     *         true means the mutation was appended, or that the player is leaving and it has nobody
     *         to act on.
     */
    public static boolean enqueueRoutedMutation(ServerPlayer player, String operation,
                                                RoutedPlayerMutation mutation) {
        return offerRoutedMutation(player, operation, mutation, false) != ClientRoutedOffer.NOT_OWNED;
    }

    /**
     * {@link #enqueueRoutedMutation} for the continuation of a packet of the player's
     * own client. What the client controls never fail-stops here: one beyond
     * {@link #MAX_CLIENT_ROUTED_MUTATIONS} unprocessed entries is dropped.
     */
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
        if (state == null) {
            throw new IllegalStateException("A5 could not bind a routed mutation state");
        }
        String label = operation == null || operation.isBlank() ? "unknown" : operation;
        synchronized (state) {
            IslandPlayerTurnSession.View view = state.session.view();
            if (!venueActive && view.phase() == IslandPlayerTurnSession.Phase.MAIN
                    && !hasOwnerAdmissionCutLocked(state)) {
                return ClientRoutedOffer.NOT_OWNED;
            }
            if (view.phase() == IslandPlayerTurnSession.Phase.DISCONNECTED
                    || state.mainDisconnectPending) {
                return ClientRoutedOffer.DROPPED;
            }
            if (state.listenerGate != null && state.listenerGate != listener) {
                throw new IllegalStateException(
                        "A5 routed mutation crossed listener identity");
            }
            if (clientDriven && state.routedIngressCount >= MAX_CLIENT_ROUTED_MUTATIONS) {
                droppedClientRoutedMutation(player, label);
                return ClientRoutedOffer.DROPPED;
            }
            if (state.routedIngressCount >= MAX_ROUTED_MUTATIONS) {
                throw new IllegalStateException(
                        "A5 routed mutation FIFO exceeded "
                                + MAX_ROUTED_MUTATIONS + " entries");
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
                // A command invoked by the exact physical-Main packet/entity body
                // must commit before that body exposes its next envelope. A foreign
                // publisher which merely overlaps the body remains at the FIFO tail;
                // overlap is not causal authority to cross an older P/E boundary.
                // The cutoff includes every earlier routed sequence so routed-command
                // FIFO is preserved when this exact reentrant publication is promoted.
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

    /** One WARN per 10 s for all players together; the rest is counted by the throttle. */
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
    private static boolean isReentrantMainBodyPublisherLocked(
            PlayerState state, ServerPlayer player) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException(
                    "A5 routed causal-authority read without state lock");
        }
        if (physicalMain(player) != MinecraftThreadCheck.YES) return false;
        if (state.mainIngressHandlerActive) return true;
        if (!state.mainEntityFallbackAdmitted
                || !Boolean.TRUE.equals(ParallelProcessor.IN_ENTITY_TICK.get())) {
            return false;
        }
        InboundPacket active = state.activeMainEntityFallback;
        return isActiveMainEntityOrdinalLocked(state, active)
                && fallbackPlayer(active) == player;
    }

    /** Carpet's fake maintenance modulo follows island L only inside its owner turn. */
    public static int carpetTickCount(int physicalTick) {
        TurnContext context = TURN.get();
        if (context == null || !isCarpetFake(context.player)) return physicalTick;
        return (int) context.island.domain.unitGameTime;
    }

    /**
     * Carpet intentionally catches {@link NullPointerException} around its combined
     * {@code super.tick()+doTick()} body. That legacy containment is safe on Main but
     * would make A5 commit a partially-applied island turn. Translate only an
     * authenticated exact Carpet owner failure so its outer NPE catch cannot hide it.
     */
    public static RuntimeException translateCarpetCombinedFailure(
            ServerPlayer player, NullPointerException failure) {
        TurnContext context = TURN.get();
        if (context != null && context.player == player && !context.late
                && isCarpetFake(player)) {
            // Carpet catches NPE around the combined vanilla body.  Install that exact
            // NPE as W before changing its surface type solely to escape Carpet's
            // catch-and-continue wrapper.  The outer A5 boundary re-selects and throws
            // the already-installed exact object.
            Throwable winner = publishFatalFailure(failure);
            return new IllegalStateException(
                    "Carpet fake-player combined island turn failed partially", winner);
        }
        return failure;
    }

    /**
     * Mark an interaction-owner invariant before vanilla's packet-error callback
     * contains the exception. Without this origin-side accounting the public A5
     * status could report {@code failures=0} after rejecting a real packet body.
     */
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

    /**
     * An island session still owns a player between turns (the frozen-server handoff's trigger). The
     * players are asked, not the live islands: a merge can have retired the island that owns one.
     */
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

    /**
     * Hands every player that an island of {@code rs} owns to Main, which holds the claims. A merge retires
     * an island and leaves its players to the next unit of the surviving one: until that ran, only the
     * players themselves still lead to their owner.
     */
    static void clearIslands(RegionizedServer rs) {
        for (IslandRegistry.PIsland island : rs.islandRegistry.islands()) clearIsland(island);
        for (ServerPlayer player : rs.level.getServer().getPlayerList().getPlayers()) {
            PlayerState state = player instanceof AsyncIslandPlayerAccess ? state(player) : null;
            IslandRegistry.PIsland owner = state == null ? null : state.listedIsland;
            if (owner != null && owner.retired && owner.level == rs.level) clearIsland(owner);
        }
    }

    /**
     * Physical Main at the head of a frozen tick, after {@link #clearIslands}: ends the handoffs now, with the
     * packets they held, so that Main has each player before the tick's bodies as in vanilla. From the task
     * queue they would end after the tick, and its listener tick would be lost.
     */
    static void landFrozenHandoffs(MinecraftServer server) {
        java.util.ArrayList<PlayerState> landed = new java.util.ArrayList<>();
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
            throw new IllegalStateException(
                    "A5 island clear crossed an owed vanilla listener tick");
        }
        for (PlayerState state : island.playerStates) {
            synchronized (state) {
                state.lifecycleInvalidated = true;
                IslandPlayerTurnSession.OwnerStamp owner = state.session.view().owner();
                Object identity = owner == null ? null : owner.playerIdentity();
                if (identity instanceof ServerPlayer player) {
                    if (state.mainDisconnectPending) {
                        // The already-published disconnect task owns terminalization.
                        // Starting MAIN_HANDOFF here would make the session temporarily
                        // non-disconnectible when that task reaches physical Main.
                        state.eligible = false;
                    } else {
                        if (state.session.view().phase()
                                == IslandPlayerTurnSession.Phase.ISLAND_READY) {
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
        // Live coordinates can cross a cell while the player's old cell is still
        // executing its turn. Adjacency to that new position cannot authorize a
        // second worker to enter the same player body.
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
        // The serial island entity pass (tickIslandEntitiesInVanillaOrder) runs
        // after the queue-only join, when every member region is already done
        // for this epoch: ColorGate eligibility below is false there by
        // construction. Its exclusive phase scope is the authority instead (this
        // worker holds the unit claim; the island is otherwise quiescent).
        // Without it a mob killing an island player failed the lifecycle fence
        // (production crash 2026-10-11 06:40, piglin melee kill).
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
            throw new IllegalStateException(
                    "A5 lifecycle body marker requires player state access");
        }
        return new LifecycleBodyToken(state(player));
    }

    /** Arms the wrapper-body completion edge before its handoff can be published. */
    static void beginLifecycleMutationBody(LifecycleBodyToken token) {
        if (token == null) {
            throw new IllegalArgumentException("A5 lifecycle body token is required");
        }
        PlayerState state = token.state;
        synchronized (state) {
            if (token.armed) {
                throw new IllegalStateException("A5 lifecycle body token armed twice");
            }
            if (state.lifecycleMutationBodyDepth == Integer.MAX_VALUE) {
                throw new IllegalStateException("A5 lifecycle body depth overflow");
            }
            token.armed = true;
            state.lifecycleMutationBodyDepth++;
        }
    }

    /**
     * Retires one unique wrapper body after its original and fence cleanup return.
     * A successful zero-depth edge stages its retained closer on this exact token;
     * publication waits until the enclosing scope has retired every token. Any
     * body/cleanup failure terminally cancels and rolls the transaction back.
     */
    static Throwable finishLifecycleMutationBody(
            LifecycleBodyToken token, Throwable primary) {
        if (token == null) {
            throw new IllegalArgumentException("A5 lifecycle body token is required");
        }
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
        // lifecycleMutationFailure is already the monitor-ordered first failure;
        // every later primary was attached to it above. Do not merge it back into
        // the later object and create a suppressed-reference cycle.
        Throwable failure = lifecycleFailure == null ? primary : lifecycleFailure;
        if (parked != null) {
            // Main reached this accepted continuation during the body. Queue it again, also
            // after a failure: its own run reports W and rolls its handoff back.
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

    /**
     * Scope-wide commit edge: after every exact token retired successfully, publish
     * one physical-Main batch for every staged closer. A failure anywhere before or
     * during that sole publication cancels all transactions without a successor.
     */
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
                if (ready == 0) {
                    return null;
                }
                batch = new LifecycleHandoffBatch(
                        server, tokens, markedBodyCount, ready);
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
            PlayerState state,
            RegionalPlayerEntityTicksV2.LifecycleMutationKind kind) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException(
                    "A5 topology-gap lifecycle update without state lock");
        }
        TrackingTopologyGap receipt = state.trackingTopologyGap;
        if (receipt == null) return;
        if (kind == RegionalPlayerEntityTicksV2.LifecycleMutationKind.SOFT_HANDOFF) {
            if (receipt.publicationDisposition
                    != TrackingPublicationDisposition.SUPPRESSED) {
                receipt.publicationDisposition = TrackingPublicationDisposition.OWED;
            }
        } else {
            receipt.publicationDisposition =
                    TrackingPublicationDisposition.SUPPRESSED;
        }
    }

    /**
     * Central lifecycle bridge. The caller already owns this A5 unit or has fenced
     * every island on physical Main. An in-body invalidation is deferred until the
     * irreversible body terminalizes; a quiescent session begins its ordered FIFO
     * handoff immediately.
     */
    static void invalidateForLifecycleMutation(
            ServerPlayer player,
            RegionalPlayerEntityTicksV2.LifecycleMutationKind kind) {
        if (kind == null) {
            throw new IllegalArgumentException("A5 lifecycle mutation kind is required");
        }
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
                    long lifecycle = ((PlayerTickPhaseStamp) player)
                            .fabrolia$playerLifecycleEpoch();
                    if (lifecycle == Long.MAX_VALUE) {
                        throw new IllegalStateException(
                                "A5 death lifecycle epoch exhausted");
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
            if (phase == IslandPlayerTurnSession.Phase.ISLAND_READY
                    || isMainHandoffPhase(phase)) {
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
        if (betweenHalves
                && kind == RegionalPlayerEntityTicksV2.LifecycleMutationKind.SOFT_HANDOFF) {
            logLifecycleMutationBetweenHalves(player, kind);
        }
    }

    private static final AtomicLong BETWEEN_HALVES_LOG_NANOS = new AtomicLong(Long.MIN_VALUE);
    private static final LongAdder BETWEEN_HALVES_MUTATIONS = new LongAdder();

    /**
     * A lifecycle mutation of a player waiting for its late half is legal but rare;
     * name its origin (at most once a minute) so a production report shows which
     * mod or vanilla path ran it.
     */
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
    static final java.util.concurrent.atomic.AtomicLong LAND_WAIT_MAX_NANOS = new java.util.concurrent.atomic.AtomicLong();
    static final LongAdder LAND_TIMEOUTS = new LongAdder();
    /** Landings skipped: inside a success body, a fence window or a held claim (the next boundary lands). */
    static final LongAdder LAND_SKIPS = new LongAdder();

    /**
     * FIX11 c4 (item 2): physical Main, right before the connection tick of its tick T, and again at
     * the post-tick boundary of T (for a routed body Main ran after the connection tick). Lands
     * the bodies Main owes a player in T before its listener tick, as vanilla runs them in T:
     * <ol>
     * <li>the A5 handoff of a player that a routed {@code tp}, {@code kill} or dimension change
     * moved before it ticked T ({@link #oweHandoffTickLocked}): the handoff batch runs now instead
     * of after the tick, so the player is Main's at its listener tick of T;</li>
     * <li>the Main ingress of a player Main ticks (the owed one, a dead player, a rider) whose head
     * is its entity body of T: the ingress task runs now, and the entity body with it, so the
     * connection tick runs the listener tick ({@code doTick}) of T right after it, instead of
     * queueing it behind an entity body that Main would run in T+1;</li>
     * <li>a player Main ticks whose listener tick of T is already queued behind its entity body
     * (the connection tick found the body not run yet: its island posts it in its entity phase,
     * which ran after Main's connection tick). At the post-tick boundary Main runs the body once
     * that island is idle, then the listener tick, before its {@code #tick} head of T+1.</li>
     * </ol>
     * Main waits for the entity body's island (it runs between that island's units) for an owed
     * handoff, a dead player or a queued listener tick, at most {@link PlayerTickOrder#WAIT_NANOS}
     * (counted; on timeout the listener tick stays queued behind the body, after Main's
     * {@code #tick} head of T+1). Otherwise (a rider before its connection tick) the body runs only
     * when its island is idle (no wait).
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
        // FIX11 c4 (item 2): a cut turn of T (an island handed its player to Main before the
        // player's turn of T, for a packet that runs on Main first) lands now: its packets, then the
        // entity body of T; the connection tick then runs the owed listener tick of T.
        java.util.ArrayList<MainHandoffContinuation> cut = null;
        java.util.ArrayList<PlayerState> cutStates = null;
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
                    // The task queue already ran it: Main still owes the listener tick of T.
                    if (phase == IslandPlayerTurnSession.Phase.MAIN && state.lastIslandTurnL != t) {
                        state.owedHandoffListenerL = t;
                        blocking = true;
                    }
                    continue;
                }
                if (cut == null) {
                    cut = new java.util.ArrayList<>(2);
                    cutStates = new java.util.ArrayList<>(2);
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
        // FIX11 c4 (item 2): listener ticks Main's connection tick of t left to the player's island
        // (noteConnSkipLocked). At the post-tick boundary of t Main waits until that island ran the
        // player's turn of t or fell back to a Main entity body of t, which then carries the
        // listener tick and lands below, before the #tick head of t+1. FIX11 c5 (item 2): a skip
        // whose wait ends unresolved stays armed (lateSkipLocked) until the island runs the turn or
        // queues the entity body (then the doTick runs late, counted), or neither (dropped, counted).
        java.util.ArrayList<PlayerState> skipped = null;
        java.util.ArrayList<IslandRegistry.PIsland> skippedVenues = null;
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
                    // FIX11 c5 (item 2): kept armed past this landing (c4 dropped it here).
                    lateSkipLocked(state, venueIslandOf(player), "sweep");
                    clearConnSkipLocked(state);
                    continue;
                }
            }
            if (skipped == null) {
                skipped = new java.util.ArrayList<>(2);
                skippedVenues = new java.util.ArrayList<>(2);
            }
            skipped.add(state);
            skippedVenues.add(venueIslandOf(player));
        }
        if (skipped != null) {
            // A skipped listener tick of t whose handoff posts the entity body of t itself (the
            // island cut the player's turn): that handoff lands first, so its body carries the
            // listener tick instead of the wait declaring it lost.
            if (landSkipHandoffs(server, t, true)) blocking = true;
            waitForSkippedTurns(skipped, skippedVenues, t);
        }
        // A listener tick of t queued behind an entity body of a player still in a Main handoff.
        if (landSkipHandoffs(server, t, false)) blocking = true;
        java.util.ArrayList<PlayerState> landed = null;
        // A landed ingress task runs vanilla and mod code that edits PlayerList.players: a respawn
        // packet removes its player and appends the successor, a command kicks, bans or spawns
        // players. A walk over the live list then fails with ConcurrentModificationException
        // (owner crash 2026-12-12 20:19:19, pre1). Walk the players listed on entry. Once a task
        // ran, skip a player that has left the list, as vanilla runs no packet of a removed
        // player. A player that joined waits for the next landing; a respawn successor keeps the
        // listener's PlayerState, which this walk has already visited.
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
            if (landed == null) landed = new java.util.ArrayList<>(2);
            landed.add(state);
        }
        if (landed == null) return;
        long start = System.nanoTime();
        boolean waited = false;
        while (true) {
            RegionScheduler.drainMainSyncOutOfPhase();
            // An entity body that ran armed the ingress again: its listener tick runs now.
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
            // FIX11 c5 (item 5): within this wait's bound.
            IslandCommands.drainRoutedBatchUntil(start + PlayerTickOrder.WAIT_NANOS);
            java.util.concurrent.locks.LockSupport.parkNanos(20_000L);
        }
        if (waited) {
            long spent = System.nanoTime() - start;
            LAND_WAITS.increment();
            LAND_WAIT_NANOS.add(spent);
            LAND_WAIT_MAX_NANOS.accumulateAndGet(spent, Math::max);
        }
    }

    /**
     * FIX11 c4 (item 2), physical Main, inside the landing at {@code t}: a listener tick of t that
     * waits behind a Main handoff runs only once that handoff completes, which its continuation
     * does from Main's task queue, possibly after the {@code #tick} head of t+1. Main runs the
     * accepted continuation now ({@link MainHandoffContinuation#landEarly}, bounded while it is
     * still offered). {@code beforeSkipWait}: players whose listener tick of t was skipped and whose
     * handoff posts their entity body of t itself; otherwise: players whose listener tick of t is
     * queued behind a pending entity body ({@link PlayerState#handoffQueuedL}). True when one landed.
     */
    private static boolean landSkipHandoffs(MinecraftServer server, long t, boolean beforeSkipWait) {
        java.util.ArrayList<MainHandoffContinuation> closers = null;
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
                        // An earlier tick's: its continuation runs from the task queue.
                        if (handoff) SKIP_HANDOFF_MISSES.increment();
                        continue;
                    }
                    // Not in a handoff any more: the continuation ran and the ingress lands below.
                    if (!handoff) continue;
                }
                MainHandoffContinuation closer = state.publishedCloser;
                if (closer == null) {
                    SKIP_HANDOFF_MISSES.increment();
                    continue;
                }
                if (closers == null) closers = new java.util.ArrayList<>(2);
                closers.add(closer);
            }
        }
        if (closers == null) return false;
        boolean landed = false;
        for (MainHandoffContinuation closer : closers) {
            if (closer.landEarly(PlayerTickOrder.WAIT_NANOS)) {
                LANDED_SKIP_HANDOFFS.increment();
                // FIX11 c5 (item 7): which of the two landings ran it.
                if (beforeSkipWait) LANDED_SKIP_HANDOFFS_BEFORE_WAIT.increment();
                landed = true;
            } else {
                // Not accepted within the bound, already run, or another handoff's continuation.
                SKIP_HANDOFF_MISSES.increment();
            }
        }
        return landed;
    }

    /**
     * FIX11 c4 (item 2), physical Main: waits until the island of each skipped player ran its turn
     * of {@code t}, fell back to a Main entity body of {@code t} (that clears the skip), or ended its
     * unit of {@code t} without either (lost, counted). Pumps the routed batch and the Main-sync work
     * the island may wait for. At most {@link PlayerTickOrder#WAIT_NANOS} (counted); after it the
     * remaining skips are lost.
     */
    private static void waitForSkippedTurns(java.util.List<PlayerState> states,
                                            java.util.List<IslandRegistry.PIsland> venues, long t) {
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
                        // The island's unit of t ended (or the bound did) with neither: FIX11 c5
                        // (item 2) keeps the listener tick armed past the wait (c4 dropped it).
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
            // FIX11 c5 (item 5): within this wait's bound.
            IslandCommands.drainRoutedBatchUntil(start + PlayerTickOrder.WAIT_NANOS);
            RegionScheduler.drainMainSyncOutOfPhase();
            java.util.concurrent.locks.LockSupport.parkNanos(20_000L);
        }
        if (waited) {
            long spent = System.nanoTime() - start;
            SKIP_WAITS.increment();
            SKIP_WAIT_NANOS.add(spent);
            SKIP_WAIT_MAX_NANOS.accumulateAndGet(spent, Math::max);
        }
    }

    /** The island that owns the chunk {@code player} stands in, or null. */
    private static IslandRegistry.PIsland venueIslandOf(ServerPlayer player) {
        if (!(player.level() instanceof ServerLevel level)) return null;
        RegionizedServer rs = RegionScheduler.forLevel(level);
        return rs == null ? null : rs.islandOwnerOfChunk(player.chunkPosition().pack());
    }

    /** Runs the armed Main ingress task of each of {@code states}. */
    private static void runQueuedIngress(java.util.List<PlayerState> states) {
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

    /** True while one of {@code states} still has a listener tick queued on Main. */
    private static boolean listenerTickPending(java.util.List<PlayerState> states) {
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

    /** True while one of {@code states} still has an entity body queued on Main. */
    private static boolean entityBodyPending(java.util.List<PlayerState> states) {
        for (PlayerState state : states) {
            synchronized (state) {
                if (state.mainEntityFallbackPending) return true;
                InboundPacket head = state.mainIngress.peekFirst();
                if (head != null && isMainEntityOrdinal(head)) return true;
            }
        }
        return false;
    }

    /**
     * FIX11 c3: physical Main, a lifecycle mutation (a routed {@code tp}, {@code kill}, dimension
     * change) of a player between two island turns. True when the player has not ticked Main's
     * current tick T yet: its last island turn was T - 1. Under the player order
     * ({@code PlayerTickOrder}) a player's tick T comes after the commands of T, so a command of T
     * finds it still owing T; vanilla runs that tick after the command, at the new position. The
     * handoff alone would drop it (the player is in MAIN_HANDOFF at Main's connection tick, and
     * the island it leaves or enters does not run it).
     */
    private static boolean owesCurrentTickLocked(PlayerState state, boolean inTurn) {
        return !(Thread.currentThread() instanceof RegionWorkerThread)
                && OrderIds.islandsOnMainClock()
                && owesTick(inTurn, state.lastIslandTurnL, MainClock.tick());
    }

    /**
     * Pure: a player between two island turns whose last turn was {@code lastTurnL} owes Main's
     * tick {@code mainTick} when it ticked the tick before (on cadence). A player further behind
     * (its island was held) is not handled here: its handoff keeps the pre-c3 behaviour.
     */
    static boolean owesTick(boolean inTurn, long lastTurnL, long mainTick) {
        return !inTurn && mainTick != Long.MIN_VALUE && lastTurnL != Long.MIN_VALUE && lastTurnL == mainTick - 1;
    }

    /**
     * FIX11 c3: the handoff owes Main's current tick T. Queues the E ordinal now (it runs first on
     * Main after the handoff, as the entity body the island would have run) and marks the listener
     * tick of T, which Main's connection tick of T queues behind it instead of skipping it. An E the
     * island unit of T posts for the same player is the same body and is dropped
     * ({@link #markMainFallback}). Both run on Main once the handoff completed (it is a Main task
     * after the tick), so after Main's {@code #tick} head of the next tick: one tick late against
     * that head, not lost.
     */
    private static void oweHandoffTickLocked(PlayerState state, ServerPlayer player) {
        ServerGamePacketListenerImpl listener = player.connection;
        if (listener == null || listener.player != player
                || !isMainHandoffPhase(state.session.view().phase())) {
            return;
        }
        long t = MainClock.tick();
        enqueueMainIngressLocked(state, listener, newMainEntityOrdinalLocked(state, listener, player));
        // FIX11 c4 (item 2): if Main's connection tick of t already skipped the listener tick, it
        // runs right behind this entity body.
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
                        .orElseThrow(() -> new IllegalStateException(
                                "A5 packet cutoff was already consumed"));
        if (packets.isEmpty()) return ReplayDisposition.CONTINUE_ENTITY;
        return replayReservedPackets(context, packets);
    }

    private static ReplayDisposition replayReservedPackets(TurnContext context,
            List<IslandPlayerTurnSession.PacketEnvelope<InboundPacket>> packets) {
        // The exact turn is also the replay capability. Reusing it distinguishes
        // an entered envelope from an untouched suffix without allocating after
        // the session has detached the reserved FIFO prefix.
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
                        new IllegalStateException(
                                "A5 player session changed inside reserved packet replay"));
            }
            IslandPlayerTurnSession.PacketEnvelope<InboundPacket> envelope =
                    packets.get(index);
            InboundPacket inbound = envelope.packet();
            if (inbound.listener != context.owner.listenerIdentity()
                    || context.player.connection != inbound.listener
                    || !envelope.owner().matchesExactly(context.owner)) {
                throw failIslandReplay(context, packets, index,
                        new IllegalStateException(
                                "stale A5 packet session reached owner replay"));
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
                    if (!context.state.session.enterIslandPacketBody(
                            context.permit)) {
                        throw new IllegalStateException(
                                "A5 packet body lost its exact reserved claim");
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
                    RegionScheduler.runSuccessBodyIfHealthy(
                            PACKETS_REPLAYED::increment);
                }
            } catch (RunningOnDifferentThreadException wrongThread) {
                // PacketUtils may already have published work before throwing this
                // sentinel. Select W before preserving only the untouched suffix.
                failure = publishFatalFailure(wrongThread);
                restoreFrom = replay.packetBodyEntered ? index + 1 : index;
            } catch (Throwable packetFailure) {
                // handle() already contained what vanilla's PacketProcessor
                // contains; anything reaching here (Fabrolia invariant, Error, OOM
                // report, a peer W refusing the lambda) is terminal for this prefix.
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
                    restoreIslandReplaySuffix(
                            context, packets, restoreFrom, false);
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
                // No packet.handle (including mod wrappers) has entered. Preserve
                // this exact envelope, the reserved suffix and the concurrent tail
                // in their original order until physical Main owns the handoff.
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
            TurnContext context,
            List<IslandPlayerTurnSession.PacketEnvelope<InboundPacket>> packets,
            int restoreFrom,
            Throwable candidate) {
        Throwable failure = publishFatalFailure(candidate);
        if (restoreFrom >= 0) {
            try {
                restoreIslandReplaySuffix(
                        context, packets, restoreFrom, false);
            } catch (Throwable cleanup) {
                failure = publishFatalFailure(FailStops.mergeFailure(failure, cleanup));
            }
        }
        return AsyncIslandPlayerTicks.<RuntimeException>rethrowAs(
                publishFatalFailure(failure));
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
            TurnContext context,
            List<IslandPlayerTurnSession.PacketEnvelope<InboundPacket>> packets,
            int fromIndex, boolean oweEntityBody) {
        int bounded = Math.max(0, Math.min(fromIndex, packets.size()));
        synchronized (context.state) {
            if (bounded < packets.size()
                    && !context.state.session.restoreIslandHeadSuffix(
                    context.permit, packets.subList(bounded, packets.size()))) {
                throw new IllegalStateException(
                        "A5 could not restore the unhandled packet suffix");
            }
            context.state.lifecycleInvalidated = true;
            if (oweEntityBody && !context.serverPlayerTickEntered
                    && !context.state.mainDisconnectPending) {
                context.state.fallbackEntityAfterHandoff = true;
            }
        }
    }

    /**
     * One entered packet body under vanilla's
     * {@code PacketProcessor.ListenerAndPacket.handle} contract: an ordinary
     * Exception from vanilla or another mod is reported through
     * {@code listener.onPacketError} (vanilla logs "Failed to handle packet …,
     * suppressing error" and records it as a suppressed exception) and the
     * caller continues with the next envelope, exactly as vanilla continues
     * with the next queued packet. Still fail-stop: a ReportedException caused
     * by OutOfMemoryError (vanilla rethrows it too), any Error, the A5 routing
     * sentinel, a failure raised by Fabrolia code, and any failure while a
     * Fabrolia fatal is already selected.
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

    /**
     * No packet of the client: the second part of a chat message, sign or book, which vanilla runs as a task
     * or a link of the chat chain, or the command of another mod. Those log or drop a failure and go on.
     */
    private static void logInProcessFailure(Packet<?> packet, Exception failure) {
        LOGGER.error("Failed to run {} of a player, continuing", packet.type(), failure);
    }

    /**
     * 26.4 moved {@code onPacketError} from PacketListener to
     * {@code PacketProcessor.Handler}; vanilla only queues listeners that are
     * both. Every A5 FIFO entry is a ServerGamePacketListenerImpl
     * ({@link #enqueuePacket} admits nothing else), which is a Handler. Any other
     * listener keeps 26.3's default body: the packet failure, reported.
     */
    static void onPacketError(PacketListener listener, Packet<?> packet, Exception failure) {
        if (listener instanceof net.minecraft.network.PacketProcessor.Handler handler) {
            handler.onPacketError(packet, failure);
            return;
        }
        throw net.minecraft.network.protocol.PacketUtils.makeReportedException(failure, packet, listener);
    }

    /**
     * The two gates vanilla applies to a queued decoded packet: a closed processor
     * (stopServer) handles nothing, and {@code ListenerAndPacket.handle} skips a
     * listener that stopped accepting messages (disconnected, or waiting for the
     * configuration switch). The A5 FIFOs defer the same packets, so the gates apply
     * where they are handled. In-process entries keep their own lifetime rules.
     */
    static boolean vanillaHandlesQueuedPacket(Packet<?> packet, PacketListener listener) {
        return packet instanceof InProcessListenerPacket
                || !vanillaPacketIngressClosed(listener) && listener.shouldHandleMessage(packet);
    }

    /**
     * True once vanilla has left its tick loop for {@code stopServer}: from then on it
     * handles no queued play packet and runs no further server tick. Vanilla sets
     * {@code stopped} directly before the call and closes its packet processor in the
     * first statement; the loaders' stopping event, in which Fabrolia ends its runtime
     * and finishes accepted portal transfers (that runs the server's queued tasks, a
     * player's ingress drain among them), comes between the two.
     */
    static boolean vanillaPacketIngressClosed(PacketListener listener) {
        if (!(listener instanceof com.axalotl.fabrolia.common.mixin.network
                .ServerCommonPacketListenerAccessor common)) return false;
        MinecraftServer server = common.fabrolia$getServer();
        return server != null && (server.isStopped()
                || ((com.axalotl.fabrolia.common.mixin.network.PacketProcessorAccessor)
                        server.packetProcessor()).fabrolia$isClosed());
    }

    public static boolean vanillaContainsPacketFailure(Exception failure) {
        if (failure instanceof net.minecraft.ReportedException reported
                && reported.getCause() instanceof OutOfMemoryError) {
            return false;
        }
        if (RegionScheduler.workerFailureOrNull() != null) return false;
        return !raisedByFabrolia(failure);
    }

    /**
     * Runs the vanilla part of a packet handler ({@code original.call}) through
     * Fabrolia's own routing/claim wrappers ({@code route}). Those wrappers are
     * success-only and select W for anything their body throws, so an exception
     * vanilla's PacketProcessor would contain is caught inside the body, the
     * wrappers finish normally (claims released), and it is rethrown afterwards
     * — out of the handler, exactly where vanilla's handler would have thrown it.
     */
    public static void runVanillaPacketBody(java.util.function.Consumer<Runnable> route,
                                            Runnable vanillaBody) {
        VanillaOutcome<Void> outcome = new VanillaOutcome<>();
        route.accept(() -> outcome.run(vanillaBody));
        outcome.get();
    }

    /**
     * Whether this throwable, a cause or a suppressed failure was raised by
     * Fabrolia: a Fabrolia exception type, or a first frame outside the JDK and
     * shared libraries that is Fabrolia code or a mixin member merged into a
     * target class (those carry the {@code fabrolia$} prefix). Frames of the
     * {@code fabrolia.api} collections count as library frames: they throw the
     * same contract exceptions for their caller that the JDK collections they
     * replace would.
     */
    static boolean raisedByFabrolia(Throwable failure) {
        java.util.Set<Throwable> seen =
                java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        java.util.ArrayDeque<Throwable> pending = new java.util.ArrayDeque<>();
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
            java.util.Collections.addAll(pending, current.getSuppressed());
        }
        return false;
    }

    private static boolean isLibraryFrame(String owner) {
        return owner.startsWith("java.") || owner.startsWith("javax.")
                || owner.startsWith("jdk.") || owner.startsWith("sun.")
                || owner.startsWith("com.sun.") || owner.startsWith("it.unimi.dsi.fastutil.")
                || owner.startsWith("com.google.") || owner.startsWith("com.mojang.serialization.")
                || owner.startsWith("com.llamalad7.") || owner.startsWith("org.spongepowered.")
                || owner.startsWith("com.axalotl.fabrolia.api.");
    }

    /**
     * Shared attach/reuse cut for listener-lifetime work published before an island
     * reservation. Caller must hold {@code state}; packet-policy compatibility may
     * extend this one predicate without opening a second admission window.
     */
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
        // The handoff can have completed its entity body before this island
        // reaches the same ordinal. Leave that tick to markMainFallback's
        // deduplication even when only safe movement remains in the queue.
        if (handoffOwnsCurrentEntityOrdinalLocked(state)) return null;

        IslandPlayerTurnSession.View view = state.session.view();
        // A completed Main prefix may leave an island-safe suffix at the head of
        // the listener FIFO. Reattach exactly that prefix instead of executing it
        // on physical Main. Every other live Main/fallback/disconnect obligation
        // remains a hard admission cut.
        boolean resumeIslandPrefix = canResumeIslandPrefixLocked(
                state, listener, player, view);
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
        if (resumeIslandPrefix) {
            moveIslandPrefixToOwnerLocked(state, listener, next);
        }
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

    /**
     * Netty cannot inspect the live venue, so it schedules a decision even for
     * movement. Refusing an otherwise safe attach just because that task is
     * queued would append a Main entity ordinal behind the very same movement.
     * A claimed drain, including an inline or tagged command, has no queued ticket.
     */
    static boolean mayTakeIngressTaskLocked(PlayerState state, ServerGamePacketListenerImpl listener) {
        MainIngressTask task = state.queuedIngressTask;
        return state.listenerGate == listener && state.mainExecutionLeases == 0
                && state.lifecycleMutationBodyDepth == 0 && state.netherReservation == null
                && (!state.mainIngressScheduled || task != null && task.listener == listener);
    }

    /**
     * Exact quiescent-Main predicate shared by the drain release edge and the next
     * island attachment. Unlike {@link #canResumeIslandPrefixLocked}, this method is
     * also called while the old Main task still owns {@code mainIngressScheduled};
     * that marker is deliberately ignored so the task can publish its release.
     */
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
        // A player body is the tick boundary after the transferred packets. It may
        // not overtake a later Main-required packet which was already accepted into
        // this same pre-body FIFO. Therefore resume only when the complete retained
        // queue is island-safe, not merely its current head.
        for (InboundPacket inbound : state.mainIngress) {
            if (inbound.listener != listener || requiresMainIngress(state, inbound)) {
                return false;
            }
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
        // The new session is installed. Disarm only its still-unentered decision
        // under the same lock as MainIngressTask.run; old queued copies stay inert
        // even if the listener has already armed a new task when they execute.
        state.queuedIngressTask = null;
        state.mainIngressScheduled = false;
        while (true) {
            InboundPacket inbound = state.mainIngress.peekFirst();
            if (inbound == null) return;
            if (requiresMainIngress(state, inbound)) {
                throw new IllegalStateException(
                        "A5 island-prefix transfer crossed a Main boundary");
            }
            if (inbound.listener != listener) {
                throw new IllegalStateException(
                        "A5 island-prefix transfer crossed listener identity");
            }
            if (state.session.enqueuePacket(owner, inbound).isEmpty()) {
                throw new IllegalStateException(
                        "A5 island-prefix transfer lost its attached owner");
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
            if (state.nextSessionEpoch.compareAndSet(observed, minimum + 1L)) {
                return minimum;
            }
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
        long currentLifecycle = ((PlayerTickPhaseStamp) player)
                .fabrolia$playerLifecycleEpoch();
        if (!lifecycleEpochMatchesPendingAuthority(
                currentLifecycle, owner.lifecycleEpoch(),
                allowAuditedLifecycleEpochAdvance)) {
            return false;
        }
        long lifecycle = allowAuditedLifecycleEpochAdvance
                ? owner.lifecycleEpoch()
                : currentLifecycle;
        return rs != null && enabledForAsync(rs) && rs.level == player.level()
                && !island.retired && ownerFieldsMatch(owner, player, player.connection,
                island, domain, lifecycle,
                classifyPlayer(player))
                && ownerLiveWithoutRoster(
                        owner, player, allowAuditedLifecycleEpochAdvance);
    }

    private static boolean ownerLiveWithoutRoster(
            IslandPlayerTurnSession.OwnerStamp owner,
            ServerPlayer player,
            boolean allowAuditedLifecycleEpochAdvance) {
        long currentLifecycle = ((PlayerTickPhaseStamp) player)
                .fabrolia$playerLifecycleEpoch();
        if (!RegionalPlayerEntityTicksV2.enabled() || owner.playerIdentity() != player
                || owner.listenerIdentity() != player.connection
                || player.connection == null || player.connection.player != player
                || player.level() != ((IslandRegistry.PIsland) owner.islandIdentity()).domainLevel()
                || ((IslandRegistry.PIsland) owner.islandIdentity()).retired
                || owner.domainIdentity() != ((IslandRegistry.PIsland) owner.islandIdentity()).domain
                || !lifecycleEpochMatchesPendingAuthority(
                currentLifecycle, owner.lifecycleEpoch(),
                allowAuditedLifecycleEpochAdvance)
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

    /**
     * Fallback-path diagnosis only: names the first {@link #eligible} condition that
     * fails, as a constant string. Re-reads live player state, so a racing change
     * reports {@code "unknown"}; it never decides anything.
     */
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
        if (player.connection == null || player.connection.player != player) {
            return "listener detached";
        }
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

    /** Fallback-path diagnosis for the region admission of {@link #tryRunEarly}. */
    private static String earlyAdmissionFallbackCause(
            RegionizedServer rs, Region region, IslandRegistry.PIsland island,
            IslandPlayerTurnSession.PlayerKind kind, ServerPlayer player,
            ServerLevel level, long currentChunk) {
        if (!enabledForAsync(rs)) return "async player ticks off";
        if (island == null || island.retired || region.domain != island.domain) {
            return "no live island";
        }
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
        // /tick freeze (steps included): island units run no body while frozen, but vanilla keeps
        // ticking players; they tick on Main (RegionalPlayerEntityTicksV2.handOffPlayersWhileFrozen).
        if (level.tickRateManager().isFrozen()
                || player.level() != level || player.isRemoved() || player.isChangingDimension()
                || player.getVehicle() != null || !player.getPassengers().isEmpty()
                || player.getCamera() != player
                || (portalProcess != null
                && !(portalProcess.portal instanceof NetherPortalBlock))
                || player.connection == null || player.connection.player != player
                || !PlayerTickKnownModEnvelope.idleForAsync(player, kind)) {
            return false;
        }
        if (player instanceof ParallelProcessor.TickGuard guard && guard.fabrolia$isPortalPending()) {
            return false;
        }
        // An open menu or a block break that still points into another island
        // (left behind by a same-level teleport) is resolved by this player's next
        // tick and menu packets: they run on Main under the global fence.
        if (PlayerRemoteState.leavesIslandVenue(player)) return false;
        return kind == IslandPlayerTurnSession.PlayerKind.CARPET
                || (player.connection.hasClientLoaded() && !player.hasDisconnected());
    }

    /**
     * Quiescent-Main snapshot used only to decide whether an island-safe FIFO head can
     * be handed back to the autonomous owner.  This mirrors the physical-listener gate:
     * a stale/missing topology or compatibility envelope simply keeps that packet on
     * Main; it never grants a speculative worker owner.
     */
    private static boolean islandVenueAvailable(ServerPlayer player) {
        if (player == null || !(player.level() instanceof ServerLevel level)) return false;
        RegionizedServer runtime = RegionScheduler.forLevel(level);
        IslandPlayerTurnSession.PlayerKind kind = classifyPlayer(player);
        if (kind == null || !enabledForAsync(runtime) || !eligible(player, level, kind)) {
            return false;
        }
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
     * Main's global entity pass reached a player whose source or Main FIFO still
     * owns an earlier turn. A completed handoff grants Main ownership, but it
     * does not let a new global entity body overtake its queued listener or E.
     *
     * @return true when the pass must not run the body itself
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
     * {@link #deferGlobalPassPlayerTick} for Main's pass over a frozen level. Game time stands still there, so
     * what a player's state records of "this tick" belongs to the last running one, whose bodies are over: it
     * must not swallow the body of a frozen tick, which is another one.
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

    /** State lock: Main owns the player, and no earlier body or listener tick of the player is still queued. */
    private static boolean nothingPrecedesMainBodyLocked(PlayerState state) {
        IslandPlayerTurnSession.View view = state.session.view();
        return view.owner() == null && !isMainHandoffPhase(view.phase())
                && !state.mainDisconnectPending && !state.mainIngressHandlerActive
                && state.owedMainEntityOrdinals == 0
                && (state.mainIngress.isEmpty() || !listenerTickQueuedLocked(state));
    }

    /**
     * FIX11 c4 (item 2), physical Main at its connection tick of T, state lock: the listener tick
     * of T is left to the player's island, which has not run the player's turn of T yet. Kept
     * until the island ran that turn, or fell back to a Main entity body of T (which then carries
     * it), or Main's post-tick boundary of T found neither ({@link #landBeforeConnections}).
     */
    private static void noteConnSkipLocked(PlayerState state, ServerGamePacketListenerImpl listener,
                                           Runnable body, IslandPlayerTurnSession.Phase phase) {
        long t = MainClock.tick();
        if (t == Long.MIN_VALUE || !OrderIds.islandsOnMainClock()) return;
        if (state.connSkippedL != Long.MIN_VALUE && state.connSkippedL != t) {
            // FIX11 c5 (item 2): an earlier skip still pending stays armed (c4 overwrote it).
            lateSkipLocked(state, venueIslandOf(listener.player), "overwrite");
        }
        state.connSkippedL = t;
        state.connSkippedBody = body;
        state.connSkippedListener = listener;
    }

    /** {@link IslandClock#contextTime()} outside an island unit (Main, or a worker between units). */
    private static final long NO_UNIT_TICK = -1L;

    /**
     * FIX11 26.4: the tick of the island unit this thread runs, else Main's tick. c4 and c5 read
     * {@link IslandClock#contextTime()} and fell back to Main's tick only on {@code Long.MIN_VALUE},
     * but it returns -1 outside a unit: on Main a noted or kept listener tick never matched its entity
     * body (the append did not happen), and an entity body Main queued recorded tick -1.
     */
    static long unitOrMainTick() {
        long l = IslandClock.contextTime();
        return l != NO_UNIT_TICK ? l : MainClock.tick();
    }

    /** A lifecycle debt replaces an ordinal of its own Main tick, for all visits to that ordinal. A unit
     * that comes to the same tick later leaves it out by {@link #hasHadTheUnitsTickLocked}. */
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

    /** FIX11 c5 (item 7): the paths that queue a player's Main entity body and append its listener tick. */
    static final int APPEND_OWED_HANDOFF = 0;
    static final int APPEND_DETACHED_FALLBACK = 1;
    static final int APPEND_IN_HANDOFF = 2;
    static final int APPEND_HANDOFF_PUBLICATION = 3;
    static final int APPEND_DEFERRED_FALLBACK = 4;
    static final int APPEND_FALLBACK_MARKER = 5;
    /** FIX11 c5 (item 7): listener ticks appended, per path above (a noted skip and a kept one alike). */
    static final java.util.concurrent.atomic.AtomicLongArray APPENDS_BY_PATH =
            new java.util.concurrent.atomic.AtomicLongArray(6);

    static String appendsByPath() {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < APPENDS_BY_PATH.length(); i++) {
            if (i > 0) b.append('/');
            b.append(APPENDS_BY_PATH.get(i));
        }
        return b.toString();
    }

    /**
     * FIX11 c4 (item 2), state lock, right after an entity body of the current tick was queued on
     * Main: if Main's connection tick of that tick left the listener tick to the island
     * ({@link #noteConnSkipLocked}), it is queued behind the body, so Main runs the player's
     * entity body and then its doTick of the tick, as vanilla does.
     */
    private static void appendSkippedListenerLocked(PlayerState state, ServerGamePacketListenerImpl listener,
                                                    int path) {
        appendSkippedListenerLocked(state, listener, path, unitOrMainTick());
    }

    /** {@code l}: the tick of the entity body just queued. */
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
            for (java.util.Iterator<LateSkip> it = state.lateSkips.iterator(); it.hasNext(); ) {
                LateSkip m = it.next();
                if (m.l() != s || m.listener() != listener || m.body() == null) continue;
                // FIX11 c5 (item 2): the entity body of a tick whose listener tick Main's wait gave
                // up on is queued now: the listener tick runs right behind it (late, not dropped).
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
        // Behind a Main handoff the body runs once the handoff completes: Main lands it at its
        // post-tick boundary of l (landBeforeConnections).
        if (isMainHandoffPhase(state.session.view().phase()) || state.pendingRealLate != null) {
            state.handoffQueuedL = l;
        }
        SKIP_RECOVERED.increment();
        if (ClockTrace.ENABLED) ClockTrace.listener(listener.player, "skipRecovered L=" + l, "-");
    }

    /** Listener ticks Main ran because an island cut the turn after Main's connection tick of the same tick. */
    static final LongAdder ISLAND_LISTENERS_QUEUED = new LongAdder();
    /** Entity bodies of cut turns that the player's new vehicle had already ticked. */
    static final LongAdder CUT_TURNS_TICKED_BY_VEHICLE = new LongAdder();

    /** Physical Main at its connection tick, state lock: the player's island runs this listener tick. */
    private static void noteIslandListenerLocked(PlayerState state, ServerGamePacketListenerImpl listener,
                                                 Runnable body) {
        long t = MainClock.tick();
        if (t == Long.MIN_VALUE || !OrderIds.islandsOnMainClock() || state.lastIslandTurnL == t) return;
        if (state.islandListener != listener) state.islandListeners.clear();
        state.islandListeners.add(t);
        state.islandListenerBody = body;
        state.islandListener = listener;
    }

    /** State lock: whether Main's connection tick of {@code l} left the listener tick to the island; once per tick. */
    private static boolean takeIslandListenerLocked(PlayerState state, ServerGamePacketListenerImpl listener, long l) {
        return state.islandListener == listener && state.islandListeners.remove(l);
    }

    /**
     * FIX11 c5 (item 2), state lock, right before a skip marker that has not resolved is cleared:
     * keeps its listener tick armed ({@link PlayerState#lateSkips}).
     */
    private static void lateSkipLocked(PlayerState state, IslandRegistry.PIsland venue, String cause) {
        if (state.connSkippedL == Long.MIN_VALUE) return;
        switch (cause) {
            case "timeout" -> SKIP_LATE_TIMEOUT.increment();
            case "unitEnded" -> SKIP_LATE_UNIT_ENDED.increment();
            case "sweep" -> SKIP_LATE_SWEEP.increment();
            default -> SKIP_LATE_OVERWRITE.increment();
        }
        if (state.lateSkips == null) state.lateSkips = new java.util.ArrayDeque<>(2);
        state.lateSkips.add(new LateSkip(state.connSkippedL, state.connSkippedBody, state.connSkippedListener,
                venue, cause));
        SKIP_LATE_OPEN.increment();
    }

    /**
     * FIX11 c5 (item 2), physical Main at its post-tick landing: a kept listener tick whose island
     * ended the unit of its tick without running the turn or queuing an entity body of that tick
     * resolved neither way. Main runs it when it ran the entity body with the player's vehicle; else it
     * is dropped ({@link #SKIP_LOST}, its state in {@link #lastSkipLoss}): whether the entity body ran
     * elsewhere is not known here, so Main does not run the listener tick alone.
     */
    private static void lateSkipResolveAtLanding(PlayerState state) {
        if (state.lateSkips == null || state.lateSkips.isEmpty()) return;
        long main = MainClock.tick();
        for (java.util.Iterator<LateSkip> it = state.lateSkips.iterator(); it.hasNext(); ) {
            LateSkip m = it.next();
            IslandRegistry.PIsland venue = m.venue();
            if (venue != null && venue.retired && m.listener() != null) {
                // The island merged or split since: its successor may still run the turn.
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

    /** Listener ticks Main queued behind an entity body it ran with the player's vehicle. */
    static final LongAdder VEHICLE_BODY_LISTENERS = new LongAdder();

    /**
     * Physical Main at its landing, state lock: the island ended its unit of {@code l} without a turn of the
     * player, whose entity body Main had run ({@link #noteMainEntityBody}): the listener tick follows it here.
     */
    private static boolean queueListenerBehindMainBodyLocked(PlayerState state,
            ServerGamePacketListenerImpl listener, Runnable body, long l) {
        if (!state.mainBodies.contains(l) || state.mainListeners.contains(l) || body == null || listener == null
                || state.listenerGate != null && state.listenerGate != listener || state.mainDisconnectPending
                || state.session.view().phase() != IslandPlayerTurnSession.Phase.MAIN) return false;
        enqueueMainIngressLocked(state, listener, InboundPacket.listenerTick(listener, body));
        VEHICLE_BODY_LISTENERS.increment();
        return true;
    }

    /** FIX11 c5 (item 2): the most Main ticks a kept listener tick stays armed. */
    private static final long LATE_SKIP_MAX_TICKS = 200L;

    private static void clearConnSkipLocked(PlayerState state) {
        state.connSkippedL = Long.MIN_VALUE;
        state.connSkippedBody = null;
        state.connSkippedListener = null;
    }

    /**
     * FIX11 c4 (diagnostic), state lock: records the state of a listener tick that was dropped
     * (counted in {@link #SKIP_LOST}), for the {@code orderids} reply.
     */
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
     * @return true when the ordinal was already served, an ordered ISLAND->MAIN
     * handoff owns it, or an authenticated disconnect cancels it before entry
     */
    private static boolean markMainFallback(ServerPlayer player, boolean scheduleEntityTick,
                                            String cause) {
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
                // FIX11 c3: the lifecycle handoff already queued this tick's E body.
                HANDOFF_OWED_DEDUPES.increment();
                return true;
            }
            if (view.phase() == IslandPlayerTurnSession.Phase.DISCONNECTED) {
                if (consumeExactTerminalPreBodyOrdinalLocked(
                        state, player, listener)) {
                    return true;
                }
                state.eligible = false;
                throw new IllegalStateException(
                        "A5 entity ordinal reached an unauthenticated terminal session");
            }
            if (state.mainDisconnectPending) {
                state.eligible = false;
                if (isExactPendingPreBodyDisconnectLocked(state, player, listener, view)) {
                    // Cadence can reach this still-listed player before its queued
                    // callback runs, including while the channel is still closing,
                    // or while physical teardown awaits its existing handoff closer.
                    // Consume only this ordinal; preserve the suffix and callback.
                    return true;
                }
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
                    throw new IllegalStateException(
                            "A5 detached Main fallback crossed listener identity");
                }
                state.listenerGate = listener;
                enqueueMainIngressLocked(state, listener,
                        newMainEntityOrdinalLocked(state, listener, player));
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

            // A later autonomous epoch is legal while the unique handoff closer is
            // waiting/running.  The old island prefix will be prepended before this E
            // marker; packets accepted after this monitor edge append behind it.
            if (isMainHandoffPhase(view.phase())) {
                // Another island that meets the player in the tick of its cut turn: Main owes that body already.
                if (state.cutTurn != null && state.cutTurn.player() == player
                        && state.cutTurn.l() == unitOrMainTick()) return true;
                enqueueMainIngressLocked(state, listener,
                        newMainEntityOrdinalLocked(state, listener, player));
                appendSkippedListenerLocked(state, listener, APPEND_IN_HANDOFF);
                return true;
            }

            // A lifecycle cut moved the player while its source still owes the late
            // close. Suppress only the source's ordinal. A different destination
            // ordinal is new work and follows the old listener slot in order.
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
                enqueueMainIngressLocked(state, listener,
                        newMainEntityOrdinalLocked(state, listener, player));
                appendSkippedListenerLocked(state, listener, APPEND_IN_HANDOFF);
                return true;
            }

            // An entered island body is never retried on Main.  A distinct island unit
            // cannot legitimately reach the same player until that body terminalizes.
            if (isActiveIslandTurnPhase(view.phase())) {
                throw new IllegalStateException(
                        "A5 entity ordinal overlapped another island body"
                                + overlapDetailLocked(state, player, view));
            }

            // Publish the exact E boundary before preparing the closer.  That closes
            // packet admission into the old session FIFO at this precise ordinal edge.
            enqueueMainIngressLocked(state, listener,
                    newMainEntityOrdinalLocked(state, listener, player));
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

    /** Caller holds {@code state}. Names both units of an overlap fail-stop:
     *  the session's island owner and the island whose pass reached the player. */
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
                + " chunk=" + net.minecraft.world.level.ChunkPos.getX(chunk)
                + "," + net.minecraft.world.level.ChunkPos.getZ(chunk)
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
            PlayerState state, ServerGamePacketListenerImpl listener,
            ServerPlayer player) {
        // Every caller queues the ordinal at once; its tick lets Main's
        // connection tick queue the listener tick of that tick behind it.
        return newMainEntityOrdinalLocked(state, listener, player, unitOrMainTick());
    }

    private static InboundPacket newMainEntityOrdinalLocked(
            PlayerState state, ServerGamePacketListenerImpl listener,
            ServerPlayer player, long l) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException(
                    "A5 Main entity ordinal allocation without state lock");
        }
        if (state.owedMainEntityOrdinals >= MAX_OWED_MAIN_ENTITY_ORDINALS) {
            throw new IllegalStateException(
                    "A5 owed Main entity ordinal FIFO exceeded "
                            + MAX_OWED_MAIN_ENTITY_ORDINALS + " entries");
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
     * State lock: queues the entity body Main owes a player after a handoff, and its listener tick.
     * After a cut turn both belong to the island's tick, also when Main has begun the next one.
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

    private static void accountMainEntityOrdinalAppendLocked(
            PlayerState state, InboundPacket inbound) {
        if (!isMainEntityOrdinal(inbound)) return;
        if (state.owedMainEntityOrdinals >= MAX_OWED_MAIN_ENTITY_ORDINALS) {
            throw new IllegalStateException(
                    "A5 owed Main entity ordinal accounting overflow");
        }
        state.owedMainEntityOrdinals++;
    }

    private static void accountMainEntityOrdinalCompletionLocked(
            PlayerState state, InboundPacket inbound) {
        if (!isMainEntityOrdinal(inbound) || state.owedMainEntityOrdinals <= 0) {
            throw new IllegalStateException(
                    "A5 owed Main entity ordinal accounting underflow");
        }
        state.owedMainEntityOrdinals--;
    }

    private static boolean isActiveMainEntityOrdinalLocked(
            PlayerState state, InboundPacket inbound) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException(
                    "A5 active Main entity ordinal read without state lock");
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
            throw new IllegalStateException(
                    "A5 deferred entity fallback lost its listener player");
        }
        state.fallbackEntityAfterHandoff = false;
        enqueueOwedBodyLocked(state, listener, current, APPEND_DEFERRED_FALLBACK);
    }

    private static void verifyMainEntityOrdinalAccountingLocked(PlayerState state) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException(
                    "A5 Main entity ordinal audit without state lock");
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
        if (state.mainEntityFallbackPending
                != (state.activeMainEntityFallback != null)) {
            throw new IllegalStateException(
                    "A5 Main entity ordinal active marker diverged");
        }
        if (state.activeMainEntityFallback != null
                && state.mainIngress.peekFirst() != state.activeMainEntityFallback) {
            throw new IllegalStateException(
                    "A5 active Main entity ordinal left the FIFO head");
        }
        if (state.mainEntityFallbackAdmitted
                && !state.mainEntityFallbackPending) {
            throw new IllegalStateException(
                    "A5 admitted Main entity ordinal lost its active marker");
        }
    }

    private static void completeMainEntityOrdinalLocked(
            PlayerState state, InboundPacket inbound) {
        if (!isActiveMainEntityOrdinalLocked(state, inbound)) {
            throw new IllegalStateException(
                    "A5 Main entity ordinal completion lost its FIFO head");
        }
        if (state.mainIngress.pollFirst() != inbound) {
            throw new IllegalStateException(
                    "A5 Main entity ordinal FIFO changed under state lock");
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
        return publishPreparedMainHandoffLocked(
                state, player, prepared.get(), scheduleEntityTick);
    }

    private static boolean schedulePacketPrefixMainHandoffLocked(
            PlayerState state, ServerPlayer player,
            IslandPlayerTurnSession.EarlyPermit<InboundPacket> permit) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException(
                    "A5 packet-prefix handoff publication without state lock");
        }
        RegionScheduler.throwWorkerFailureIfAny();
        if (state.mainDisconnectPending
                || !explicitLifecycleMutationPending(state)
                && state.mainInteractionPacket == null) {
            return false;
        }
        Optional<IslandPlayerTurnSession.MainHandoff<InboundPacket>> prepared =
                state.session.preparePacketPrefixMainHandoff(permit);
        if (prepared.isEmpty()) return false;
        state.fallbackEntityAfterHandoff = true;
        state.publishedCloser = null;
        boolean published = publishPreparedMainHandoffLocked(
                state, player, prepared.get(), true);
        // FIX11 c4 (item 2): an island unit handed the player over before its turn of L.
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
        return publishPreparedMainHandoffLocked(
                state, player, handoff, scheduleEntityTick, null);
    }

    /**
     * {@code afterAccept}: fixed writes that belong to the same cut as the session's
     * MAIN_HANDOFF CAS (the late close's terminal bookkeeping); they run only if that
     * CAS succeeded and before the closer can enter.
     */
    private static boolean publishPreparedMainHandoffLocked(
            PlayerState state, ServerPlayer player,
            IslandPlayerTurnSession.MainHandoff<InboundPacket> handoff,
            boolean scheduleEntityTick, Runnable afterAccept) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException(
                    "A5 prepared Main handoff publication without state lock");
        }
        MainHandoffContinuation closer = null;
        try {
            var server = ParallelProcessor.getServer();
            if (server == null) throw new IllegalStateException("A5 handoff lost its server");
            Object sourceIdentity = handoff.oldOwner().islandIdentity();
            if (!(sourceIdentity instanceof IslandRegistry.PIsland source)) {
                throw new IllegalStateException(
                        "A5 Main handoff lost its source island identity");
            }
            validateMainHandoffSource(handoff.oldOwner(), source);
            if (ClockTrace.ENABLED) ClockTrace.handoffPublished(player, state, scheduleEntityTick);
            closer = new MainHandoffContinuation(
                    server, source, state, player, handoff, scheduleEntityTick);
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
            // cancelBeforePublication serializes an enqueue-then-throw scheduler
            // with its possibly queued Runnable before the exact session rollback.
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
            throw AsyncIslandPlayerTicks.<RuntimeException>rethrowAs(
                    publishFatalFailure(failure));
        }
    }

    /** Fixed, allocation-free session CAS used only from a scheduler healthy cut. */
    private static void acceptPreparedMainHandoffLocked(
            PlayerState state,
            IslandPlayerTurnSession.MainHandoff<InboundPacket> handoff) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException(
                    "A5 Main handoff acceptance without PlayerState lock");
        }
        if (!state.session.acceptMainHandoff(handoff)) {
            throw new IllegalStateException(
                    "A5 prepared Main handoff lost its exact source frame");
        }
    }

    /**
     * Current-tick OFFERING receipt for a terminal player handoff.  The queued task
     * may be physically visible before the terminal success cut, but cannot enter its
     * handoff body until that cut publishes ACCEPTED.  Cancellation is a terminal
     * no-body cleanup edge; the caller already selected and propagates its exact W.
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

        private TurnHandoffReceipt(
                MinecraftServer server, PlayerState state, ServerPlayer player) {
            this.server = Objects.requireNonNull(server, "server");
            this.state = Objects.requireNonNull(state, "state");
            this.player = Objects.requireNonNull(player, "player");
        }

        /** Fallible queue offer; caller still owns PlayerState and the running permit. */
        private synchronized void preparePublication() {
            if (executionState != NEW) {
                throw new IllegalStateException(
                        "A5 terminal handoff receipt offered more than once");
            }
            publisherThread = Thread.currentThread();
            executionState = OFFERING;
            try {
                server.schedule(new TickTask(server.getTickCount(), this));
            } catch (Throwable publicationFailure) {
                // Keep the receipt OFFERING until the owner installs this exact
                // failure as W; only its subsequent cancelPublication may wake an
                // enqueue-then-throw task into the no-body CANCELLED edge.
                throw AsyncIslandPlayerTicks.<RuntimeException>rethrowAs(
                        publicationFailure);
            }
            if (executionState != OFFERING) {
                throw new IllegalStateException(
                        "A5 terminal handoff ran before receipt acceptance");
            }
        }

        /** Fixed receipt write used only as the last operation of the healthy cut. */
        private synchronized void acceptPublication() {
            if (executionState != OFFERING) {
                throw new IllegalStateException(
                        "A5 terminal handoff lost its OFFERING receipt");
            }
            executionState = ACCEPTED;
        }

        /** Failure-path no-body cancellation; preserves the caller's selected W. */
        private synchronized Throwable cancelPublication(Throwable primary) {
            if (executionState == NEW || executionState == OFFERING) {
                executionState = CANCELLED;
                return primary;
            }
            if (executionState == CANCELLED || executionState == TERMINAL) {
                return primary;
            }
            return FailStops.mergeFailure(primary, new IllegalStateException(
                    "A5 terminal handoff cancellation crossed accepted body entry"));
        }

        private void runInlineIfNeeded() {
            if (inlineAttempt) run();
        }

        @Override
        public void run() {
            if (executionState == OFFERING
                    && Thread.currentThread() == publisherThread) {
                // Defensive direct scheduler: the physical offer returns first; the
                // publisher invokes us once outside PlayerState/lifecycle locks.
                inlineAttempt = true;
                return;
            }
            while (executionState == OFFERING) {
                Thread.onSpinWait();
            }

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
                    // A post-physics close never offers a receipt: it entered its
                    // Main handoff in its own cut (closeRealLateIntoMainHandoffLocked).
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
                    // TERMINAL is mandatory task cleanup.  A peer W selected
                    // while it was published still forbids this physical-Main
                    // continuation from returning normally to BlockableEventLoop.
                    RegionScheduler.commitSuccessIfHealthy(() -> {});
                } catch (Throwable peerFailure) {
                    failure = publishFatalFailure(peerFailure);
                }
            }
            if (failure != null) {
                FailStops.rethrow(publishFatalFailure(failure));
            }
        }
    }

    /**
     * One unique physical-Main continuation for a quiescent island-to-Main close.
     * MAIN_HANDOFF is already the exact per-player exclusion edge: after the owner
     * body terminalizes, no later island turn can reserve that player. A lifecycle
     * closer is therefore retained until its exact wrapper-body edge; every other
     * closer is published only after beginMainHandoff observed ISLAND_READY. The
     * physical-Main Runnable executes once without polling the whole source-island
     * claim and without returning a retry successor.
     */
    private static final class LifecycleHandoffBatch implements Runnable {
        private final MinecraftServer server;
        private final List<LifecycleBodyToken> tokens;
        private final int markedBodyCount;
        private final int readyCount;
        /** Writes are monitor-serialized; volatile lets an offered Main task await its receipt. */
        private volatile int executionState;
        private Throwable cancellationFailure;
        private Thread publisherThread;
        private volatile boolean inlineAttempt;
        /** FIX11 c4: run by {@link #landBeforeConnections}; the queued copy then returns at once. */
        private boolean landedEarly;

        private static final int NEW = 0;
        private static final int PUBLISHING = 1;
        private static final int PUBLISHED = 2;
        private static final int RUNNING = 3;
        private static final int TERMINAL = 4;
        private static final int CANCELLED = 5;

        private LifecycleHandoffBatch(
                MinecraftServer server, List<LifecycleBodyToken> tokens,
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
                throw new IllegalStateException(
                        "A5 lifecycle handoff batch published more than once");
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
                throw AsyncIslandPlayerTicks.<RuntimeException>rethrowAs(
                        winner);
            }
            if (executionState != PUBLISHING) {
                throw new IllegalStateException(
                        "A5 lifecycle handoff batch ran before publication acceptance");
            }
        }

        /** Fixed receipt CAS used only inside the scheduler success-vs-W cut. */
        private synchronized void acceptPublication() {
            if (executionState != PUBLISHING) {
                throw new IllegalStateException(
                        "A5 lifecycle handoff batch lost its publication receipt");
            }
            executionState = PUBLISHED;
        }

        /** The server task queue's entry: nothing to do once Main landed the batch early. */
        private void runFromQueue() {
            if (landedEarly) return;
            run();
        }

        /** FIX11 c4: physical Main, before the connection tick: run the accepted batch now. */
        private boolean landEarly() {
            if (landedEarly || executionState != PUBLISHED) return false;
            landedEarly = true;
            run();
            return true;
        }

        /** True when a staged closer of this batch owes Main's current tick. */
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
            if (executionState == PUBLISHING
                    && Thread.currentThread() == publisherThread) {
                // Defensive direct scheduler: return from schedule() without
                // body entry, then replay exactly once after receipt acceptance.
                inlineAttempt = true;
                return;
            }
            while (executionState == PUBLISHING) {
                Thread.onSpinWait();
            }
            Throwable failure = null;
            synchronized (this) {
                if (executionState == CANCELLED) {
                    failure = cancellationFailure;
                    if (failure == null) {
                        failure = new IllegalStateException(
                                "A5 cancelled lifecycle handoff batch lost its exact failure");
                    }
                    // Even a structurally impossible cancellation state is W before
                    // the first staged closer is touched by terminal rollback.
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
                            // Keep the token rollback-capable until this exact
                            // closer wins body entry against generation W.  If W
                            // won first, the lambda is never entered and the
                            // unconditional finally below cancels/aborts it.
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
                    // Close the shared start gate before terminal rollback. Main
                    // cannot run another task here, and workers must not start a
                    // successor while this batch exhausts its remaining closers.
                    failure = publishFatalFailure(thrown);
                } finally {
                    failure = cancelAndAbortAllLocked(failure);
                    executionState = TERMINAL;
                }
            }
            if (failure == null) {
                try {
                    // Rollback exhaustion and TERMINAL publication are mandatory
                    // cleanup.  Linearize the task's normal return only afterward.
                    RegionScheduler.commitSuccessIfHealthy(() -> {});
                } catch (Throwable peerFailure) {
                    failure = publishFatalFailure(peerFailure);
                }
            }
            if (failure != null) {
                throw AsyncIslandPlayerTicks.<RuntimeException>rethrowAs(
                        publishFatalFailure(failure));
            }
        }

        private synchronized Throwable cancelAndAbortAll(Throwable primary) {
            if (executionState == NEW || executionState == PUBLISHING
                    || executionState == PUBLISHED) {
                cancellationFailure = primary;
                executionState = CANCELLED;
            }
            return cancelAndAbortAllLocked(primary);
        }

        private Throwable cancelAndAbortAllLocked(Throwable primary) {
            return cancelStagedLifecycleHandoffs(tokens, markedBodyCount, primary);
        }
    }

    private static final class MainHandoffContinuation implements Runnable {
        private final MinecraftServer server;
        private final IslandRegistry.PIsland source;
        private final PlayerState state;
        private final ServerPlayer player;
        private final IslandPlayerTurnSession.MainHandoff<InboundPacket> handoff;
        private final boolean scheduleEntityTick;
        /** Monitor writes; volatile lets a physically visible task await its receipt. */
        private volatile int executionState;
        /** Exact publication/body failure carried by a terminally cancelled task. */
        private Throwable cancellationFailure;
        private Thread publisherThread;
        private volatile boolean inlineAttempt;
        /** FIX11 c4: Main ran this continuation before its connection tick; the queued task is a no-op. */
        private volatile boolean landedEarly;

        private static final int NEW = 0;
        private static final int OFFERING = 1;
        private static final int ACCEPTED = 2;
        private static final int RUNNING = 3;
        private static final int TERMINAL = 4;
        private static final int CANCELLED = 5;

        /** FIX11 c4 (diagnostic): the execution state, and whether Main landed it early. */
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

        /** Marks a staged closer immediately before its unique batch invocation. */
        private synchronized void admitLifecycleBatchExecution() {
            if (executionState != NEW) {
                throw new IllegalStateException(
                        "A5 lifecycle handoff continuation lost its staged state");
            }
            executionState = ACCEPTED;
        }

        /**
         * Offer exactly once, then accept both the prepared session transaction and
         * this Runnable receipt in one generation success-vs-W cut.  The physical
         * task may observe OFFERING, but cannot enter the handoff body until the cut
         * writes ACCEPTED last.  Inline/offer-then-throw ambiguity stays OFFERING so
         * the caller can select exact W, cancel, and roll back without replay.
         */
        private void publishOnce() {
            publishOnce(null);
        }

        /**
         * {@code afterAccept}: fixed writes of the caller's own terminal edge. They run in
         * the same cut, after the session CAS and before ACCEPTED lets the task enter.
         */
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
                    throw new IllegalStateException(
                            "A5 Main handoff ran before receipt acceptance");
                }
            }
            RegionScheduler.commitSuccessIfHealthy(() -> acceptPublication(afterAccept));
        }

        /** Fixed receipt write, deliberately last in the shared healthy cut. */
        private synchronized void acceptPublication(Runnable afterAccept) {
            if (executionState != OFFERING) {
                throw new IllegalStateException(
                        "A5 Main handoff lost its OFFERING receipt");
            }
            acceptPreparedMainHandoffLocked(state, handoff);
            if (afterAccept != null) afterAccept.run();
            executionState = ACCEPTED;
        }

        /**
         * FIX11 c4 (item 2): physical Main, before its connection tick, outside the player's state
         * lock: runs the accepted continuation now instead of from the task queue (which then skips
         * it). Waits at most {@code boundNanos} while the publisher still offers it; false when it
         * was not accepted by then, already ran or was cancelled.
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
            // A lifecycle body of the player is active: the queued task runs the continuation.
            landedEarly = false;
            return false;
        }

        @Override
        public void run() {
            if (landedEarly) return;
            runOnce(true);
        }

        /**
         * Physical Main, this monitor, before RUNNING. A lifecycle body of this player that
         * began after the continuation was offered is still active: on an island coordinator
         * (a mob kills the player, its pearl lands, it mounts, inside the serial entity pass)
         * or further up Main's own stack. The close waits for the body's end, as a closer
         * staged inside a body does. One state-lock cut with begin/finishLifecycleMutationBody:
         * either this reads depth 0, or the depth-zero edge finds the parked continuation.
         * {@code fromQueue}: the caller consumed the queued task, so the continuation is parked;
         * an early landing leaves its queued task as the one ticket. A session has one
         * MAIN_HANDOFF claim, so at most one accepted continuation can be parked.
         */
        private boolean waitsForLifecycleBody(boolean fromQueue) {
            synchronized (state) {
                if (state.lifecycleMutationBodyDepth == 0) return false;
                if (fromQueue) {
                    if (state.parkedCloser != null && state.parkedCloser != this) {
                        // Overwriting would drop a closer and freeze its player silently.
                        throw new IllegalStateException(
                                "A5 a second Main handoff continuation parked behind one lifecycle body");
                    }
                    state.parkedCloser = this;
                }
            }
            HANDOFF_BODY_WAITS.increment();
            return true;
        }

        /** The depth-zero edge of the body this continuation was parked behind; any thread. */
        private void requeueAfterLifecycleBody() {
            server.schedule(new TickTask(server.getTickCount(), this));
        }

        /** False: a lifecycle body of the player is active and the continuation did not start. */
        private boolean runOnce(boolean fromQueue) {
            if (executionState == OFFERING
                    && Thread.currentThread() == publisherThread) {
                // A direct scheduler is an ambiguous offer, never authority to run
                // inline under PlayerState. The publisher selects W and cancels.
                inlineAttempt = true;
                return true;
            }
            while (executionState == OFFERING) {
                Thread.onSpinWait();
            }
            Throwable failure = null;
            synchronized (this) {
                if (executionState == CANCELLED) {
                    failure = cancellationFailure;
                    if (failure == null) {
                        failure = new IllegalStateException(
                                "A5 cancelled Main handoff lost its exact failure");
                    }
                    // The cancellation invariant is authoritative before session
                    // rollback can expose any ownership state to another body.
                    failure = publishFatalFailure(failure);
                } else if (executionState != ACCEPTED) {
                    failure = publishFatalFailure(new IllegalStateException(
                            "A5 Main handoff continuation executed more than once"));
                } else if (server.isSameThread() && waitsForLifecycleBody(fromQueue)) {
                    // Still ACCEPTED: no body entered, no rollback owed. Off physical Main the
                    // check below fails loud instead.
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
                                finishMainHandoff(
                                        state, player, handoff, scheduleEntityTick));
                        if (ClockTrace.ENABLED) ClockTrace.handoffDone(player);
                    }
                } catch (Throwable thrown) {
                    // Publish before rollback so no other Fabrolia body can enter
                    // while this exact continuation exhausts terminal cleanup.
                    failure = publishFatalFailure(thrown);
                } finally {
                    // A failure from the first FIFO-copy step can leave
                    // MAIN_HANDOFF intact. Roll it back before this unique Runnable
                    // becomes terminal; successful MAIN publication is a no-op here.
                    try {
                        failure = containMainHandoffFailure(
                                state, handoff, failure);
                    } catch (Throwable cleanup) {
                        failure = FailStops.mergeFailure(failure, cleanup);
                    }
                    executionState = TERMINAL;
                }
            }
            synchronized (state) {
                // Nobody asks for a finished one, and its source island keeps the level in memory.
                if (state.publishedCloser == this) state.publishedCloser = null;
            }
            if (failure == null) {
                try {
                    // Successful containment is a no-op, but TERMINAL remains
                    // mandatory cleanup.  Do not let a peer W in that tail turn
                    // this queued Main continuation into a normal task return.
                    RegionScheduler.commitSuccessIfHealthy(() -> {});
                } catch (Throwable peerFailure) {
                    failure = publishFatalFailure(peerFailure);
                }
            }
            if (failure != null) {
                throw AsyncIslandPlayerTicks.<RuntimeException>rethrowAs(
                        publishFatalFailure(failure));
            }
            return true;
        }

        /** Cancel an unentered publication, including an accepted failed-generation carrier. */
        private synchronized void cancelBeforePublication(Throwable primary) {
            if (executionState == NEW
                    || executionState == OFFERING
                    || executionState == ACCEPTED) {
                cancellationFailure = primary;
                executionState = CANCELLED;
                return;
            }
            if (executionState != CANCELLED && executionState != TERMINAL) {
                throw new IllegalStateException(
                        "A5 Main handoff cancellation crossed its active body");
            }
        }
    }

    /**
     * Cancel a never-entered continuation, then exhaust the exact session rollback.
     * The caller's failure always remains primary; cancellation/rollback failures
     * are diagnostic suppressed state only.
     */
    private static Throwable cancelStagedLifecycleHandoffs(
            List<LifecycleBodyToken> tokens, int markedBodyCount, Throwable primary) {
        Throwable failure = primary;
        for (int index = markedBodyCount - 1; index >= 0; index--) {
            try {
                LifecycleBodyToken token = tokens.get(index);
                MainHandoffContinuation closer = token.completedHandoff;
                token.completedHandoff = null;
                if (closer != null) {
                    failure = cancelAndAbortMainHandoff(closer, failure);
                }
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
            failure = abortUnfinishedMainHandoff(
                    closer.state, closer.handoff, failure);
        } catch (Throwable cleanup) {
            failure = FailStops.mergeFailure(failure, cleanup);
        }
        return failure;
    }

    private static void validateMainHandoffSource(
            IslandPlayerTurnSession.OwnerStamp owner,
            IslandRegistry.PIsland source) {
        if (owner.islandIdentity() != source
                || owner.islandId() != source.id
                || owner.islandGeneration() != source.gen
                || owner.domainIdentity() != source.domain) {
            throw new IllegalStateException(
                    "A5 Main handoff crossed its captured source island generation/domain");
        }
    }

    /** Roll back an exact failed closer before its failure escapes Main. */
    private static Throwable containMainHandoffFailure(
            PlayerState state,
            IslandPlayerTurnSession.MainHandoff<InboundPacket> handoff,
            Throwable failure) {
        if (failure == null) return null;
        return abortUnfinishedMainHandoff(state, handoff, failure);
    }

    /** Allocation-free exact rollback used only on a terminal failure path. */
    private static Throwable abortUnfinishedMainHandoff(
            PlayerState state,
            IslandPlayerTurnSession.MainHandoff<InboundPacket> handoff,
            Throwable failure) {
        synchronized (state) {
            if (state.session.abortMainHandoff(handoff)) {
                // Only the exact MAIN_HANDOFF -> ISLAND_READY rollback needs an
                // admission cut while the caller reports the failed closer.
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
            // MAIN/DISCONNECTED (or an already rolled-back stale claim) is a
            // terminal result owned by another exact edge. Never poison it with
            // lifecycleInvalidated merely because a later publication step threw.
            return failure;
        }
    }

    /**
     * Append to the listener-lifetime boundary queue. While an island or its closer
     * owns the session, the queue itself is the admission cut; scheduling a probing
     * Main task here would let that task run before the closer and add one guaranteed
     * physical-server tick of latency. Once the session is quiescent MAIN, only an
     * exact Main-required head arms the drain.
     */
    private static void enqueueMainIngressLocked(PlayerState state,
                                                 ServerGamePacketListenerImpl listener,
                                                 InboundPacket inbound) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException("A5 Main ingress publication without state lock");
        }
        if (state.listenerGate != null && state.listenerGate != listener) {
            throw new IllegalStateException("A5 Main ingress crossed listener identity");
        }
        if (isMainEntityOrdinal(inbound)) {
            if (inbound.listener() != listener
                    || fallbackPlayer(inbound).connection != listener) {
                throw new IllegalStateException(
                        "A5 Main entity ordinal crossed listener/player identity");
            }
            if (state.owedMainEntityOrdinals >= MAX_OWED_MAIN_ENTITY_ORDINALS) {
                throw new IllegalStateException(
                        "A5 owed Main entity ordinal FIFO exceeded "
                                + MAX_OWED_MAIN_ENTITY_ORDINALS + " entries");
            }
        }
        state.listenerGate = listener;
        state.mainIngress.addLast(inbound);
        accountMainEntityOrdinalAppendLocked(state, inbound);
        armMainIngressIfRequiredLocked(state, listener);
    }

    private static void prependMainIngressLocked(PlayerState state,
                                                 ServerGamePacketListenerImpl listener,
                                                 List<IslandPlayerTurnSession.PacketEnvelope<InboundPacket>> suffix) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException("A5 Main ingress prepend without state lock");
        }
        if (state.listenerGate != null && state.listenerGate != listener) {
            throw new IllegalStateException("A5 Main ingress suffix crossed listener identity");
        }
        state.listenerGate = listener;
        for (IslandPlayerTurnSession.PacketEnvelope<InboundPacket> envelope : suffix) {
            InboundPacket inbound = envelope.packet();
            if (isMainEntityOrdinal(inbound) || inbound.listenerTick != null
                    || inbound.listener != listener || inbound.isRoutedMutation()) {
                throw new IllegalStateException(
                        "A5 Main ingress suffix has stale/internal listener work");
            }
        }
        for (int index = suffix.size() - 1; index >= 0; index--) {
            InboundPacket inbound = suffix.get(index).packet();
            state.mainIngress.addFirst(inbound);
        }
        // The handoff is still MAIN_DRAINING here. Its closer first publishes MAIN,
        // then makes one scheduling decision from the complete detached FIFO.
    }

    /** True only while a routed mutation covered by the active causal cutoff exists. */
    private static boolean hasCausalRoutedCandidateLocked(PlayerState state) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException("A5 causal ingress decision without state lock");
        }
        if (state.causalRoutedCutoff == 0L) return false;
        if (noRoutedOrSoleRoutedAtTailLocked(state)) {
            InboundPacket sole = state.routedIngressCount == 1 ? state.mainIngress.peekLast() : null;
            if (sole != null && sole.routedSequence() <= state.causalRoutedCutoff) return true;
            state.causalRoutedCutoff = 0L;
            return false;
        }
        for (InboundPacket candidate : state.mainIngress) {
            if (state.netherReservation != null
                    && candidate == state.netherReservation.marker) return false;
            if (candidate.isRoutedMutation()
                    && candidate.routedSequence() <= state.causalRoutedCutoff) {
                return true;
            }
        }
        state.causalRoutedCutoff = 0L;
        return false;
    }

    /**
     * The causal-cutoff scans look for the first routed mutation in FIFO order. Two
     * common shapes need no walk over the ordinary packets in front of it: no routed
     * entry is left, or the only one is the newest envelope (a packet handler's own
     * continuation, appended behind everything its client had already sent). A
     * client that queued 60 000 book edits made every one of them walk the whole
     * queue: 3.5 s of Main for 360 kB (2026-11-18). With a Nether reservation
     * marker in the queue the scans keep their marker rule.
     */
    private static boolean noRoutedOrSoleRoutedAtTailLocked(PlayerState state) {
        if (state.netherReservation != null) return false;
        if (state.routedIngressCount == 0) return true;
        if (state.routedIngressCount != 1) return false;
        InboundPacket last = state.mainIngress.peekLast();
        return last != null && last.isRoutedMutation();
    }

    /** Caller holds state and the session has already published quiescent MAIN. */
    private static boolean shouldRunMainIngressHeadLocked(
            PlayerState state, ServerGamePacketListenerImpl listener) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException("A5 Main ingress route without state lock");
        }
        if (state.netherReservation != null
                && state.mainIngress.peekFirst() == state.netherReservation.marker) return false;
        InboundPacket head = state.mainIngress.peekFirst();
        if (head == null) return false;
        if (hasCausalRoutedCandidateLocked(state) || requiresMainIngress(state, head)) return true;
        ServerPlayer player = listener.player;
        return !islandPrefixHeadMayResumeLocked(
                state, listener, player, state.session.view());
    }

    /**
     * Main may inspect the live venue before arming. A decoded Netty producer
     * instead publishes one Main decision task without reading player state;
     * that task returns an island-safe suffix to the next exact island attach.
     */
    private static void armMainIngressIfRequiredLocked(
            PlayerState state, ServerGamePacketListenerImpl listener) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException("A5 Main ingress arm without state lock");
        }
        if (state.netherReservation != null
                && state.mainIngress.peekFirst() == state.netherReservation.marker) return;
        if (state.mainIngressScheduled || state.mainIngress.isEmpty()
                || state.session.view().phase() != IslandPlayerTurnSession.Phase.MAIN
                || RegionalPlayerEntityTicksV2.isPhysicalServerThread(
                ParallelProcessor.getServer())
                && !shouldRunMainIngressHeadLocked(state, listener)) {
            return;
        }
        state.mainIngressScheduled = true;
        scheduleMainIngressTaskLocked(state, listener);
    }

    private static void scheduleMainIngressTaskLocked(PlayerState state,
                                                      ServerGamePacketListenerImpl listener) {
        if (!Thread.holdsLock(state) || !state.mainIngressScheduled) {
            throw new IllegalStateException("A5 Main ingress schedule without ownership");
        }
        try {
            var server = ParallelProcessor.getServer();
            if (server == null) {
                throw new IllegalStateException("A5 Main ingress lost its server");
            }
            MainIngressTask task = new MainIngressTask(state, listener);
            state.queuedIngressTask = task;
            server.schedule(new TickTask(server.getTickCount(), task));
        } catch (Throwable publicationFailure) {
            // This call hands off the sole listener-chain task. A rejected server
            // schedule may never leave the admission marker permanently closed with
            // no runnable able to observe it.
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
     * Synchronous publication receipt for the tagged task installed at vanilla's
     * original {@code MinecraftServer.execute} callsite. The packet may sit behind
     * an older listener envelope (and this check normally runs from the currently
     * active outer handler), so identity presence rather than FIFO-head position is
     * the authority. Once retained, a pending disconnect cannot turn this result
     * false and manufacture a second vanilla task.
     */
    static boolean ownsQueuedMainCommand(
            PlayerState expectedState, ServerGamePacketListenerImpl listener,
            Packet<?> packet) {
        if (expectedState == null || listener == null || packet == null) return false;
        int ownership;
        synchronized (expectedState) {
            ownership = queuedMainCommandOwnershipLocked(
                    expectedState, listener, packet);
        }
        if (ownership < 0) {
            failExactMainCommand(
                    "A5 retained Main command marker crossed its exact listener state");
            return false;
        }
        return ownership > 0;
    }

    /** 0 absent, 1 exact retained marker, -1 retained but structurally corrupt. */
    private static int queuedMainCommandOwnershipLocked(
            PlayerState state, ServerGamePacketListenerImpl listener,
            Packet<?> packet) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException(
                    "A5 queued Main command ownership read without state lock");
        }
        if (!AsyncIslandPacketContinuations.isMainCommandPacket(packet)) return 0;

        int matches = 0;
        boolean exactEnvelope = false;
        for (InboundPacket inbound : state.mainIngress) {
            if (inbound.packet() != packet) continue;
            matches++;
            exactEnvelope = !inbound.entityOrdinal()
                    && !inbound.isRoutedMutation()
                    && inbound.listener() == listener;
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

    /** 0 absent, 1 exact retained terminal marker, -1 duplicate/corrupt. */
    private static int terminalMainCommandOwnershipLocked(
            PlayerState state, ServerGamePacketListenerImpl listener,
            Packet<?> packet) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException(
                    "A5 terminal Main command ownership read without state lock");
        }
        int matches = 0;
        for (Packet<?> retained : state.terminalMainCommands) {
            if (retained == packet) matches++;
        }
        if (matches == 0) return 0;
        if (matches != 1
                || !AsyncIslandPacketContinuations.isMainCommandPacket(packet)
                || state.listenerGate != listener
                || state.session.view().phase()
                != IslandPlayerTurnSession.Phase.DISCONNECTED
                || !(listener instanceof AsyncIslandListenerAccess access)
                || access.fabrolia$asyncIslandPlayerState() != state) {
            return -1;
        }
        return 1;
    }

    /**
     * A running exact command may wait only behind an already-active E marker or
     * an older exact command marker in the same listener FIFO. Ordinary envelopes
     * are not blockers: its physical-Main slot drains those predecessors directly.
     */
    private static boolean exactMainCommandBlockedLocked(
            PlayerState state, ServerGamePacketListenerImpl listener,
            Packet<?> packet) {
        if (!Thread.holdsLock(state)
                || queuedMainCommandOwnershipLocked(state, listener, packet) != 1) {
            throw new IllegalStateException(
                    "A5 exact Main command blocker read lost its retained marker");
        }
        verifyMainEntityOrdinalAccountingLocked(state);
        InboundPacket active = state.activeMainEntityFallback;
        if (active != null) {
            if (!isActiveMainEntityOrdinalLocked(state, active)) {
                throw new IllegalStateException(
                        "A5 exact Main command found a detached active E predecessor");
            }
            return true;
        }
        for (InboundPacket inbound : state.mainIngress) {
            if (state.netherReservation != null
                    && inbound == state.netherReservation.marker) return true;
            if (inbound.packet() == packet) return false;
            if (AsyncIslandPacketContinuations
                    .isMainCommandPacket(inbound.packet())) {
                if (inbound.entityOrdinal() || inbound.isRoutedMutation()
                        || inbound.listener() != listener) {
                    throw new IllegalStateException(
                            "A5 exact Main command predecessor was structurally corrupt");
                }
                return true;
            }
        }
        throw new IllegalStateException(
                "A5 exact Main command blocker scan missed its target marker");
    }

    /**
     * The command waits for its FIFO predecessors ({@link #exactMainCommandBlockedLocked}), and also
     * while a body of this listener runs further up the stack ({@link #ownListenerBodyBelowLocked}).
     * The deferred task is scheduled again when that body ends: a drain's end
     * ({@link #scheduleFirstDeferredMainCommand}) or the end of the listener's own Main lease
     * ({@link #resumeAfterOwnMainLeaseLocked}).
     */
    private static boolean exactMainCommandMustWaitLocked(
            PlayerState state, ServerGamePacketListenerImpl listener,
            Packet<?> packet) {
        boolean blocked = exactMainCommandBlockedLocked(state, listener, packet);
        return blocked || ownListenerBodyBelowLocked(state, listener, packet);
    }

    /**
     * State lock, inside the exact command task of {@code packet}: a body of this listener runs further
     * up the stack, and a vanilla managed block inside it (a respawn's or an End exit's wait for its spawn
     * chunk, {@code /reload}) pumped this command task. That body is a handler of the listener's Main
     * ingress, a command task of the listener (its body waits), or the listener's own direct Main body
     * under its execution lease (a Main-owned player's listener tick, which runs the player's portal). The
     * command must not open a second body of the listener under it.
     */
    private static boolean ownListenerBodyBelowLocked(
            PlayerState state, ServerGamePacketListenerImpl listener, Packet<?> packet) {
        return state.mainIngressHandlerActive || state.mainExecutionLeases > 0
                || AsyncIslandPacketContinuations.exactMainCommandListenerTaskBelow(packet, listener);
    }

    /**
     * State lock: the wait is for the listener's own direct Main body alone (a held lease, no handler of
     * the listener's ingress). No drain end reschedules it, so the lease's end must
     * ({@link #mainIngressLeaseParked}).
     */
    private static boolean parkBehindOwnMainLeaseLocked(PlayerState state) {
        if (state.mainExecutionLeases <= 0 || state.mainIngressHandlerActive) return false;
        state.mainIngressLeaseParked = true;
        OWN_LEASE_WAITS.increment();
        return true;
    }

    /**
     * Physical Main, after the last Main execution lease of the listener ended with work parked behind it
     * ({@link PlayerState#mainIngressLeaseParked}): a drain that met the lease left its marker
     * ({@code mainIngressScheduled}) closed without a queued task, so the drain is scheduled again; it
     * ends with the first deferred command. A command task that met the lease is scheduled through
     * {@link #scheduleFirstDeferredMainCommand}, also after a disconnect during the lease. As vanilla
     * runs the packets that arrived during a tick in the next one, this runs them after the body.
     * Runs in the state cut that released the last lease ({@link MainExecutionLease#finish}); returns
     * the listener whose first deferred command the caller schedules after leaving the lock, or null
     * when the rescheduled drain owns that command.
     */
    private static ServerGamePacketListenerImpl resumeAfterOwnMainLeaseLocked(PlayerState state) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException("A5 lease resume without state lock");
        }
        ServerGamePacketListenerImpl listener = state.listenerGate;
        if (listener == null) {
            throw new IllegalStateException("A5 Main work parked behind a lease lost its listener gate");
        }
        IslandPlayerTurnSession.Phase phase = state.session.view().phase();
        if (phase == IslandPlayerTurnSession.Phase.MAIN) {
            if (state.mainIngressHandlerActive) {
                throw new IllegalStateException(
                        "A5 Main ingress handler active when its listener's lease ended");
            }
            if (state.mainIngressScheduled && state.queuedIngressTask == null) {
                scheduleMainIngressTaskLocked(state, listener);
                return null;
            }
        } else if (phase != IslandPlayerTurnSession.Phase.DISCONNECTED) {
            // Work parks behind a lease only when a body under that lease pumped a task of this
            // listener (a managed block). The listener-tick lease exists only in MAIN and holds
            // MAIN against island attach, so only a disconnect ends MAIN meanwhile.
            // tryRunMainTrackingView also takes a lease in ISLAND_READY, but its body
            // (ChunkMap.updateChunkTracking) never pumps the task queue, so nothing parks behind
            // it. Parked work in any other phase is a broken invariant.
            throw new IllegalStateException(
                    "A5 Main work parked behind a lease found phase " + phase);
        }
        return listener;
    }

    /** The original/deferred tagged TickTask itself is the retained drain owner. */
    private static void retainExactMainCommandDrainLocked(
            PlayerState state, ServerGamePacketListenerImpl listener) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException(
                    "A5 exact Main command drain claim without state lock");
        }
        if (state.mainIngressScheduled) return;
        if (state.listenerGate != listener
                || state.mainIngress.isEmpty()
                || state.session.view().phase()
                != IslandPlayerTurnSession.Phase.MAIN) {
            throw new IllegalStateException(
                    "A5 exact Main command could not retain its Main drain marker");
        }
        state.mainIngressScheduled = true;
    }

    /** The current tagged task may drain an older island-safe ordinary prefix on Main. */
    private static boolean exactMainCommandTargetRetainedLocked(
            PlayerState state, ServerGamePacketListenerImpl listener) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException(
                    "A5 exact Main command target scan without state lock");
        }
        for (InboundPacket inbound : state.mainIngress) {
            if (AsyncIslandPacketContinuations.exactMainCommandTaskActive(
                    inbound.packet(), listener)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Publish only the first command marker's deferred baton. A later deferred
     * command can never overtake an earlier command whose original Main slot has
     * not run yet.
     */
    private static void scheduleFirstDeferredMainCommand(
            PlayerState state, ServerGamePacketListenerImpl listener) {
        Packet<?> deferred = null;
        synchronized (state) {
            if (state.listenerGate != listener) return;
            if (state.session.view().phase()
                    == IslandPlayerTurnSession.Phase.DISCONNECTED) {
                Packet<?> first = state.terminalMainCommands.peekFirst();
                if (first != null
                        && AsyncIslandPacketContinuations.deferredExactMainCommand(
                        first, listener)) {
                    deferred = first;
                }
            } else {
                for (InboundPacket inbound : state.mainIngress) {
                    if (state.netherReservation != null
                            && inbound == state.netherReservation.marker) break;
                    if (!AsyncIslandPacketContinuations
                            .isMainCommandPacket(inbound.packet())) {
                        continue;
                    }
                    if (inbound.entityOrdinal() || inbound.isRoutedMutation()
                            || inbound.listener() != listener) {
                        throw new IllegalStateException(
                                "A5 deferred Main command scan found a corrupt marker");
                    }
                    if (AsyncIslandPacketContinuations.deferredExactMainCommand(
                            inbound.packet(), listener)) {
                        deferred = inbound.packet();
                        retainExactMainCommandDrainLocked(state, listener);
                    }
                    break;
                }
            }
        }
        if (deferred != null) {
            AsyncIslandPacketContinuations.scheduleDeferredExactMainCommand(
                    deferred, listener);
        }
    }

    /** Consume or defer one exact command against the retained terminal FIFO. */
    private static void drainTerminalExactMainCommand(
            PlayerState state, ServerGamePacketListenerImpl listener,
            Packet<?> packet) {
        synchronized (state) {
            if (terminalMainCommandOwnershipLocked(state, listener, packet) != 1) {
                failExactMainCommand(
                        "A5 terminal Main command lost its retained order receipt");
                return;
            }
            // An older retained command first; or a body of this listener runs further up the stack
            // (its managed block pumped this task): wait until it ended. A handler's drain reschedules
            // it when it returns (also on its disconnected return), a command task when it completes,
            // the listener's own lease when it ends.
            boolean nested = ownListenerBodyBelowLocked(state, listener, packet);
            if (state.terminalMainCommands.peekFirst() != packet || nested) {
                if (nested) {
                    NESTED_COMMAND_DEFERRALS.increment();
                    parkBehindOwnMainLeaseLocked(state);
                }
                AsyncIslandPacketContinuations.deferExactMainCommandTask(
                        packet, listener);
                return;
            }
            if (state.terminalMainCommands.pollFirst() != packet) {
                failExactMainCommand(
                        "A5 terminal Main command FIFO changed under state lock");
                return;
            }
        }
        runFailStopMainTask(() -> {
            handle(packet, listener);
            PACKETS_REPLAYED.increment();
        });
        AsyncIslandPacketContinuations.completeExactMainCommandTask(
                packet, listener);
        scheduleFirstDeferredMainCommand(state, listener);
    }

    /**
     * Body of the one exact globally-queued command task. A retained marker is
     * consumed through the ordinary listener FIFO; a marker removed by an exact
     * terminal disconnect still executes its original vanilla task body directly.
     * Every other absence is a lost-body invariant and therefore fail-stop.
     */
    static void drainExactMainCommand(
            PlayerState state, ServerGamePacketListenerImpl listener,
            Packet<?> packet, MinecraftServer server) {
        if (state == null || listener == null || packet == null || server == null
                || !RegionalPlayerEntityTicksV2.isPhysicalServerThread(server)
                || !AsyncIslandPacketContinuations.isMainCommandPacket(packet)
                || !AsyncIslandPacketContinuations.exactMainCommandTaskActive(
                        packet, listener)) {
            failExactMainCommand(
                    "A5 exact Main command task escaped its physical-Main capability");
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
            blocked = queued
                    && exactMainCommandMustWaitLocked(state, listener, packet);
            if (queued && !blocked && state.mainExecutionLeases > 0) OWN_LEASE_COMMAND_TASKS.increment();
            // The unblocked tagged task is itself the drain owner. A blocked
            // command still needs the older decision to process its prefix.
            if (queued && !blocked) state.queuedIngressTask = null;
        }

        if (corrupt) {
            failExactMainCommand(
                    "A5 exact Main command task found a corrupt retained FIFO marker");
            return;
        }
        if (terminallyRetained) {
            drainTerminalExactMainCommand(state, listener, packet);
            return;
        }
        if (blocked) {
            synchronized (state) {
                if (queuedMainCommandOwnershipLocked(state, listener, packet) != 1
                        || !exactMainCommandMustWaitLocked(
                        state, listener, packet)) {
                    failExactMainCommand(
                            "A5 exact Main command blocker changed before deferral");
                    return;
                }
                if (ownListenerBodyBelowLocked(state, listener, packet)) {
                    NESTED_COMMAND_DEFERRALS.increment();
                    parkBehindOwnMainLeaseLocked(state);
                }
                AsyncIslandPacketContinuations.deferExactMainCommandTask(
                        packet, listener);
            }
            return;
        }
        if (queued) {
            drainMainIngress(state, listener);
            boolean markerRemains;
            boolean nowBlocked;
            boolean terminalRetained;
            synchronized (state) {
                int ownership = queuedMainCommandOwnershipLocked(
                        state, listener, packet);
                int terminalOwnership = ownership == 0
                        ? terminalMainCommandOwnershipLocked(
                        state, listener, packet) : 0;
                if (ownership < 0 || terminalOwnership < 0) {
                    failExactMainCommand(
                            "A5 exact Main command drain corrupted its FIFO marker");
                    return;
                }
                markerRemains = ownership > 0;
                nowBlocked = markerRemains
                        && exactMainCommandMustWaitLocked(state, listener, packet);
                terminalRetained = terminalOwnership > 0;
            }
            if (markerRemains) {
                if (!nowBlocked) {
                    failExactMainCommand(
                            "A5 exact Main command task returned before consuming its marker");
                    return;
                }
                synchronized (state) {
                    if (queuedMainCommandOwnershipLocked(state, listener, packet) != 1
                            || !exactMainCommandMustWaitLocked(
                            state, listener, packet)) {
                        failExactMainCommand(
                                "A5 exact Main command blocker changed before late deferral");
                        return;
                    }
                    if (ownListenerBodyBelowLocked(state, listener, packet)) {
                        NESTED_COMMAND_DEFERRALS.increment();
                        parkBehindOwnMainLeaseLocked(state);
                    }
                    AsyncIslandPacketContinuations.deferExactMainCommandTask(
                            packet, listener);
                }
                return;
            }
            if (!AsyncIslandPacketContinuations.exactMainCommandBodyEntered(
                    packet, listener)) {
                if (!terminalRetained) {
                    failExactMainCommand(
                            "A5 exact Main command marker disappeared before body entry");
                    return;
                }
                drainTerminalExactMainCommand(state, listener, packet);
                return;
            }
            AsyncIslandPacketContinuations.completeExactMainCommandTask(
                    packet, listener);
            scheduleFirstDeferredMainCommand(state, listener);
            return;
        }
        failExactMainCommand(
                "A5 exact Main command task lost its retained FIFO marker");
    }

    private static void failExactMainCommand(String message) {
        FailStops.rethrow(publishFatalFailure(new IllegalStateException(message)));
    }

    /** Candidate selected by pollMainIngressLocked, without removing its body. */
    private static InboundPacket peekMainIngressLocked(PlayerState state) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException("A5 Main ingress peek without state lock");
        }
        if (state.causalRoutedCutoff != 0L) {
            if (noRoutedOrSoleRoutedAtTailLocked(state)) {
                InboundPacket sole = state.routedIngressCount == 1 ? state.mainIngress.peekLast() : null;
                if (sole != null && sole.routedSequence() <= state.causalRoutedCutoff) return sole;
                return state.mainIngress.peekFirst();
            }
            for (InboundPacket candidate : state.mainIngress) {
                if (state.netherReservation != null
                        && candidate == state.netherReservation.marker) break;
                if (candidate.isRoutedMutation()
                        && candidate.routedSequence() <= state.causalRoutedCutoff) {
                    return candidate;
                }
            }
        }
        return state.mainIngress.peekFirst();
    }

    /**
     * Selects the next Main envelope. During one handler, routed mutations receive a
     * causal cutoff: every routed entry accepted up to that cutoff (including an older
     * command already sitting behind ordinary packets) runs before the next ordinary
     * envelope. This preserves both routed-command FIFO and synchronous handler effects.
     */
    private static InboundPacket pollMainIngressLocked(PlayerState state) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException("A5 Main ingress poll without state lock");
        }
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
                    if (state.netherReservation != null
                            && candidate == state.netherReservation.marker) break;
                    if (candidate.isRoutedMutation()
                            && candidate.routedSequence() <= state.causalRoutedCutoff) {
                        iterator.remove();
                        accountRoutedRemovalLocked(state, candidate);
                        return candidate;
                    }
                }
            }
            state.causalRoutedCutoff = 0L;
        }
        InboundPacket inbound = state.mainIngress.peekFirst();
        // An accepted entity ordinal remains the authoritative FIFO head until its
        // guarded vanilla body succeeds.  Packet entries are removed before handle
        // entry so a refused scheduler permit can restore them as before.
        if (isMainEntityOrdinal(inbound)) return inbound;
        inbound = state.mainIngress.pollFirst();
        accountRoutedRemovalLocked(state, inbound);
        return inbound;
    }

    private static void accountRoutedRemovalLocked(PlayerState state,
                                                   InboundPacket inbound) {
        if (inbound == null || !inbound.isRoutedMutation()) return;
        if (state.routedIngressCount <= 0) {
            throw new IllegalStateException("A5 routed ingress accounting underflow");
        }
        state.routedIngressCount--;
    }

    /**
     * Physical-Main packet replay for compatibility/lifecycle intervals. The task
     * marker remains published through the exact Main-required prefix; when an
     * island-safe suffix reaches the head, the marker is released under the same
     * state lock while the non-empty queue remains the next attach admission token.
     */
    private static void drainMainIngress(PlayerState state,
                                         ServerGamePacketListenerImpl listener) {
        boolean[] packetBodyEntered = new boolean[1];
        Throwable failure = null;
        ServerPlayer entityFallback = null;
        // Island claim this drain holds across consecutive own-venue heads (see
        // retargetMainIngressVenueClaim); released before any other head and
        // before every exit of the loop.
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
                            && state.session.view().phase()
                            == IslandPlayerTurnSession.Phase.DISCONNECTED) {
                        disconnectedReturn = true;
                        break;
                    }
                    failure = publishFatalFailure(FailStops.mergeFailure(failure,
                            new IllegalStateException(
                                    "A5 Main ingress lost its listener gate")));
                    break;
                }
                IslandPlayerTurnSession.Phase phase = state.session.view().phase();
                if (phase != IslandPlayerTurnSession.Phase.MAIN) {
                    // This task was admitted against a MAIN token. Observing any
                    // other phase here means its publication overtook the unique
                    // handoff/terminal edge. Returning normally and replaying the
                    // same ingress on tick+1 would hide that ordering failure and
                    // manufacture a skipped-tick successor.
                    failure = publishFatalFailure(FailStops.mergeFailure(failure,
                            new IllegalStateException(
                                    "A5 Main ingress overtook its MAIN ownership edge: "
                                            + phase)));
                    break;
                }
                if (parkBehindOwnMainLeaseLocked(state)) {
                    // A managed block inside the listener's own direct Main body (its listener tick: an
                    // End exit's wait for the spawn chunk) pumped this drain. Vanilla keeps the player's
                    // packets in PacketProcessor meanwhile; they must not run inside the player's own
                    // tick. The marker stays closed with no queued task, the lease's end schedules the
                    // drain again (resumeAfterOwnMainLeaseLocked). A lease of a handler of this drain itself
                    // (a replayed listener tick) has the handler active and never parks.
                    leaseParked = true;
                    break;
                }
                if (!state.mainIngress.isEmpty()
                        && !shouldRunMainIngressHeadLocked(state, listener)
                        && !exactMainCommandTargetRetainedLocked(
                        state, listener)) {
                    // The exact Main-required prefix is complete. Publish the task
                    // marker open while retaining the island-safe suffix itself as
                    // the attach admission token; the next region ordinal transfers
                    // that suffix before entering the player body.
                    state.mainIngressScheduled = false;
                    break;
                }
                InboundPacket selected = peekMainIngressLocked(state);
                if (selected != null
                        && AsyncIslandPacketContinuations
                        .isMainCommandPacket(selected.packet())
                        && !AsyncIslandPacketContinuations.exactMainCommandTaskActive(
                                selected.packet(), listener)) {
                    // Only the task occupying vanilla's original global executor
                    // slot may remove this marker. Keep the listener-chain schedule
                    // closed; the tagged task will drain older causal predecessors
                    // before consuming this exact packet identity.
                    break;
                }
                inbound = pollMainIngressLocked(state);
                if (inbound == null) {
                    if (state.fallbackEntityAfterHandoff) {
                        // Legacy lifecycle containment is single-shot, but it still
                        // becomes a real FIFO marker before any body can be published.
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
                                new IllegalStateException(
                                        "A5 Main entity ordinal overlapped a packet handler")));
                        break;
                    }
                    if (vanillaPacketIngressClosed(listener)) {
                        // stopServer has begun and vanilla runs no further tick: the
                        // owed ordinal retires without a body (the region pool that
                        // would have run it is already stopped) and the FIFO goes on.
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
                            failure = publishFatalFailure(FailStops.mergeFailure(
                                    failure, retirementFailure));
                            break;
                        }
                        continue;
                    }
                    try {
                        if (state.mainIngress.peekFirst() != inbound
                                || state.mainEntityFallbackPending
                                || state.activeMainEntityFallback != null
                                || state.owedMainEntityOrdinals <= 0) {
                            throw new IllegalStateException(
                                    "A5 Main entity ordinal activation lost its FIFO boundary");
                        }
                        state.activeMainEntityFallback = inbound;
                        state.mainEntityFallbackAdmitted = false;
                        state.mainEntityFallbackPending = true;
                        entityFallback = fallbackPlayer(inbound);
                    } catch (Throwable activationFailure) {
                        failure = publishFatalFailure(FailStops.mergeFailure(
                                failure, activationFailure));
                    }
                    break;
                }
                if (state.mainIngressHandlerActive) {
                    failure = publishFatalFailure(FailStops.mergeFailure(failure,
                            new IllegalStateException(
                                    "A5 Main ingress entered two handler bodies concurrently")));
                    break;
                }
                if (state.mainEntityFallbackPending
                        || state.activeMainEntityFallback != null) {
                    failure = publishFatalFailure(FailStops.mergeFailure(failure,
                            new IllegalStateException(
                                    "A5 Main packet handler overlapped an entity ordinal")));
                    break;
                }
                ownVenueHead = state.mainInteractionPacket != inbound
                        && isOwnVenueIngressHead(inbound, listener);
                if (state.mainExecutionLeases > 0) OWN_LEASE_INGRESS_HANDLERS.increment();
                state.mainIngressHandlerActive = true;
            }

            Throwable packetFailure = null;
            packetBodyEntered[0] = false;
            try {
                IslandRegistry.PIsland venue = ownVenueHead
                        ? ownVenueIsland(inbound, listener) : null;
                if (venueClaim != null && venueClaim != venue && !endsClientTick(inbound)) {
                    IslandRegistry.PIsland released = venueClaim;
                    venueClaim = null;
                    IslandCommands.mainRelease(released);
                }
                boolean terminalDuringClaim = false;
                while (venue != null && venueClaim == null && !IslandCommands.mainHolds(venue)) {
                    // The same blocking claim the head's own owner wrapper would
                    // take; nested mainClaimScoped calls inside the body inherit it.
                    IslandCommands.mainClaim(venue);
                    venueClaim = venue;
                    // The wait may pump a routed disconnect or a routed move. A
                    // clean terminal disconnect ends a deferred listener tick
                    // without its body (exactly the wrapper's post-claim rule).
                    synchronized (state) {
                        terminalDuringClaim = inbound.listenerTick != null
                                && isExactCleanTerminalDisconnectLocked(
                                state, listener.player, listener);
                    }
                    if (terminalDuringClaim) break;
                    // After a move the head needs the island the player is in now: movement has no other claim.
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
                    // Match PacketProcessor's connection-local rejection, before
                    // admitting packet.handle (including block-break mutation).
                    // Entered handlers report like PacketProcessor through handle().
                    RegionScheduler.throwWorkerFailureIfAny();
                    onPacketError(inbound.listener, inbound.packet,
                            new IllegalArgumentException("Expected packet sequence nr >= 0"));
                } else if (inbound.listenerTick != null) {
                    if (!terminalDuringClaim) replayMainListenerTick(state, listener, body);
                } else if (state.mainInteractionPacket == inbound) {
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
                // handle() already contained what vanilla's PacketProcessor
                // contains. What reaches here is a Fabrolia invariant, an Error, an
                // OOM report or a refused admission: select W; onPacketError and
                // the next FIFO envelope are forbidden successors.
                packetFailure = publishFatalFailure(thrown);
            }
            synchronized (state) {
                if (!state.mainIngressHandlerActive) {
                    packetFailure = publishFatalFailure(FailStops.mergeFailure(packetFailure,
                            new IllegalStateException(
                                    "A5 Main ingress handler marker disappeared")));
                }
                state.mainIngressHandlerActive = false;
                if (packetFailure == null && state.mainInteractionPacket == inbound) {
                    state.mainInteractionPacket = null;
                }
                if (packetFailure != null && !packetBodyEntered[0]) {
                    try {
                        restoreMainIngressBeforeBodyLocked(state, inbound);
                    } catch (Throwable cleanup) {
                        packetFailure = publishFatalFailure(
                                FailStops.mergeFailure(packetFailure, cleanup));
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
                // Retain the listener-chain admission marker and untouched FIFO.
                // The fail-stop boundary, not a successor task/body, owns the suffix.
                break;
            }
        }
        } catch (Throwable escaping) {
            // An invariant failure in the loop head must not retain the venue
            // claim: every later all-island quiesce would spin on Main's own claim.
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
            // A disconnect inside the last handler moved the listener's command markers to its
            // terminal FIFO. A command task pumped inside that handler waited for it; publish it now,
            // or nothing would (the drain's task does not run again).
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
     * Heads whose only island venue is the receiving player's own body: the
     * deferred listener tick (claims the player's chunk island) and the vehicle
     * control packets (claim the root vehicle's chunk island). A MAIN-phase rider
     * sends both every tick; each used to take — and wait for — that same island
     * claim separately, and the island could start a whole new unit in every gap
     * between two heads. One drain now holds the claim across such a run.
     *
     * <p>Movement and the hotbar normally run in the player's own turn on the island. Behind a packet that needs
     * Main, such as the use of a block, they run here, and no wrapper of their handlers claims the island: a step
     * tramples farmland, presses plates and falls to death, all of it in blocks and items that the island ticks.
     * A passenger's packet turns the head and sets the position anew, beside the ride's own tick. Its claim costs no
     * second wait: the vehicle packet or the player's tick that follows needs the same island.
     */
    private static boolean isOwnVenueIngressHead(InboundPacket inbound,
                                                 ServerGamePacketListenerImpl listener) {
        if (inbound.listenerTick != null) return true;
        Packet<?> packet = inbound.packet;
        return packet instanceof net.minecraft.network.protocol.game.ServerboundMoveVehiclePacket
                || packet instanceof net.minecraft.network.protocol.game.ServerboundPaddleBoatPacket
                || packet instanceof net.minecraft.network.protocol.game.ServerboundMovePlayerPacket
                || packet instanceof net.minecraft.network.protocol.game.ServerboundAcceptTeleportationPacket
                || packet instanceof net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
    }

    /**
     * The end of a client's tick follows every movement and resets the marks that movement left. It keeps the claim of
     * the movement before it, so that no unit of the island starts between two of them, but takes none of its own.
     */
    private static boolean endsClientTick(InboundPacket inbound) {
        return inbound.packet instanceof net.minecraft.network.protocol.game.ServerboundClientTickEndPacket;
    }

    /** The live island an own-venue head's body would claim, or null when it would take none. */
    private static IslandRegistry.PIsland ownVenueIsland(InboundPacket inbound,
                                                         ServerGamePacketListenerImpl listener) {
        ServerPlayer player = listener.player;
        if (player == null || !(player.level() instanceof ServerLevel level)) return null;
        RegionizedServer runtime = RegionScheduler.forLevel(level);
        if (runtime == null || !runtime.asyncActive || runtime.currentThreadHoldsAllClaims()) {
            return null;
        }
        Entity venue = inbound.listenerTick != null ? player : player.getRootVehicle();
        IslandRegistry.PIsland owner = runtime.islandOwnerOfChunk(venue.chunkPosition().pack());
        return owner == null || owner.retired ? null : owner;
    }

    /** Restore only a Main envelope whose scheduler permit refused before handle entry. */
    private static void restoreMainIngressBeforeBodyLocked(
            PlayerState state, InboundPacket inbound) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException(
                    "A5 Main ingress pre-body restore without state lock");
        }
        if (isMainEntityOrdinal(inbound)) {
            throw new IllegalStateException(
                    "A5 Main entity ordinal reached packet-envelope restore");
        }
        state.mainIngress.addFirst(inbound);
        if (inbound.isRoutedMutation()) {
            if (state.routedIngressCount >= MAX_ROUTED_MUTATIONS) {
                throw new IllegalStateException(
                        "A5 routed ingress accounting overflow during pre-body restore");
            }
            state.routedIngressCount++;
        }
    }

    /**
     * Hands the listener-lifetime chain token to MAIN_SYNC.  The state marker was
     * published before this call; its completion is the only edge which may expose
     * an empty lane to a later island reservation.
     */
    private static void publishMainEntityFallback(
            PlayerState state, ServerGamePacketListenerImpl listener,
            ServerPlayer player) {
        if (!RegionScheduler.isActive()) {
            throw new IllegalStateException(
                    "A5 accepted Main entity ordinal lost its live region pool");
        }
        synchronized (state) {
            InboundPacket active = state.activeMainEntityFallback;
            if (!isActiveMainEntityOrdinalLocked(state, active)
                    || fallbackPlayer(active) != player
                    || active.listener() != listener) {
                throw new IllegalStateException(
                        "A5 Main entity ordinal publication lost its exact FIFO marker");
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
                    // W owns the listener chain.  The accepted E marker deliberately
                    // stays active at the FIFO head; no cleanup may turn publication
                    // failure into a successfully consumed/skipped tick.
                    if (!isActiveMainEntityOrdinalLocked(
                            state, state.activeMainEntityFallback)) {
                        throw new IllegalStateException(
                                "A5 failed Main entity publication lost its marker");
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
     * Main-side ownership admission for one exact E marker. Entity liveness is not
     * part of this protocol: {@link RegionScheduler#drainMainSyncTicks()} owns the
     * vanilla removed-entity gate after this check. In particular {@code /kill}
     * publishes {@code RemovalReason.KILLED} without a listener disconnect; rejecting
     * that player here would turn vanilla's no-body result into a false lost-ordinal
     * failure. Only the completion edge may consume a refused marker, after proving
     * either an authenticated disconnect or an exact removed-player replacement.
     */
    private static boolean admitMainEntityFallback(
            PlayerState state, ServerGamePacketListenerImpl listener,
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
                    && state.session.view().phase()
                    == IslandPlayerTurnSession.Phase.MAIN;
            if (admitted) {
                if (state.mainEntityFallbackAdmitted) {
                    throw new IllegalStateException(
                            "A5 Main entity ordinal was admitted twice");
                }
                state.mainEntityFallbackAdmitted = true;
                state.ordinalTickCount = player.tickCount;
                if (active == state.cutTurnOrdinal) {
                    state.cutTurnOrdinal = null;
                    if (player.tickCount != state.cutTurnTickCount) {
                        // The packets of the cut turn mounted the player, and the vehicle ticked
                        // after them in the same unit: its passenger loop ran this body, as in
                        // vanilla, whose entity loop skips a passenger.
                        CUT_TURNS_TICKED_BY_VEHICLE.increment();
                        return false;
                    }
                }
            }
            return admitted;
        }
    }

    /** Physical-Main completion edge for one ordered fallback body. */
    private static void finishMainEntityFallback(
            PlayerState state, ServerGamePacketListenerImpl listener) {
        boolean drainInline = false;
        synchronized (state) {
            try {
                if (!state.mainEntityFallbackPending
                        && !state.mainIngressScheduled
                        && isExactCleanTerminalDisconnectLocked(
                        state, listener.player, listener)) {
                    return;
                }
                if (!state.mainEntityFallbackPending
                        || !state.mainIngressScheduled
                        || state.listenerGate != listener) {
                    throw new IllegalStateException(
                            "A5 Main entity fallback lost its listener-lifetime chain token");
                }
                if (!state.mainEntityFallbackAdmitted) {
                    // A physical disconnect can finish its vanilla body while the
                    // already-owned MAIN_HANDOFF closer is still the only actor which
                    // may publish DISCONNECTED. In that exact window the queued E
                    // body did not enter and must stay retained for that closer to
                    // clear; reopening/consuming it here would be the real skipped
                    // tick. This is an ownership transfer to the terminal closer,
                    // not a broad removed/pending suppression rule.
                    if (physicalDisconnectHandoffOwnsOrdinalLocked(
                            state, listener.player, listener)) {
                        TERMINAL_PRE_BODY_CANCELLATIONS.increment();
                        return;
                    }
                    if (playerReplacementRetiresOrdinalLocked(state, listener)) {
                        REPLACEMENT_PRE_BODY_CANCELLATIONS.increment();
                    } else {
                        // Every other refusal would silently consume an accepted tick.
                        throw new IllegalStateException(
                                "A5 Main entity ordinal lost exact cancellation authority");
                    }
                }
                InboundPacket completed = state.activeMainEntityFallback;
                if (state.cutTurnOrdinal != null && state.mainEntityFallbackAdmitted) {
                    // The island had begun its next unit before Main took over the cut turn: the body of that
                    // tick was queued first. It does not stand for the one of the cut turn.
                    state.cutTurnTickCount += fallbackPlayer(completed).tickCount - state.ordinalTickCount;
                }
                completeMainEntityOrdinalLocked(state, completed);
                if (state.fallbackEntityAfterHandoff) {
                    convertDeferredFallbackToMarkerLocked(state, listener);
                }
                if (state.mainIngress.isEmpty()) {
                    state.mainIngressScheduled = false;
                } else if (shouldRunMainIngressHeadLocked(state, listener)) {
                    // Completion runs on physical Main inside the MAIN_SYNC fixed
                    // point. Drain the next FIFO prefix inline so a backlog can catch
                    // up; scheduling only one successor per wall tick would leave a
                    // permanent 20 Hz backlog behind a 20 Hz island cadence.
                    drainInline = true;
                } else {
                    state.mainIngressScheduled = false;
                }
            } catch (Throwable failure) {
                // This callback follows an entered MAIN_SYNC entity body.  Keep the
                // listener-chain monitor held until its exact W is globally visible.
                FailStops.rethrow(publishFatalFailure(failure));
            }
        }
        if (drainInline) drainMainIngress(state, listener);
        finishReadyTrackingTopologyGap(state);
    }

    /**
     * Exact no-body receipt for vanilla respawn/shadow replacement. The listener
     * lifetime remains the same, but its live player pointer now names a different
     * entity and the old marker target has reached a permanent removed state.
     * Removal alone is not authority: {@code /kill} keeps the same listener player
     * until respawn and therefore continues through the normal removed-entity gate.
     */
    private static boolean playerReplacementRetiresOrdinalLocked(
            PlayerState state, ServerGamePacketListenerImpl listener) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException(
                    "A5 player replacement ordinal receipt checked without state lock");
        }
        InboundPacket active = state.activeMainEntityFallback;
        if (listener == null
                || state.mainEntityFallbackAdmitted
                || !state.mainIngressScheduled
                || state.mainDisconnectPending
                || state.listenerGate != listener
                || !isActiveMainEntityOrdinalLocked(state, active)
                || active.listener() != listener
                || state.session.view().phase()
                != IslandPlayerTurnSession.Phase.MAIN) {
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
     * Exact non-entered E ownership retained by a physical disconnect whose vanilla
     * body has completed but whose pre-existing MAIN_HANDOFF transaction still owns
     * the sole terminalization edge. The marker deliberately remains in the FIFO;
     * the handoff closer publishes MAIN and then clears the complete listener
     * generation through {@code terminalizeMainListenerLocked}.
     */
    private static boolean physicalDisconnectHandoffOwnsOrdinalLocked(
            PlayerState state, ServerPlayer player,
            ServerGamePacketListenerImpl listener) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException(
                    "A5 physical disconnect ordinal receipt checked without state lock");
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

    private static void finishMainHandoff(
            PlayerState state, ServerPlayer player,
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
                handoff.oldOwner().listenerIdentity()
                        instanceof ServerGamePacketListenerImpl game ? game : null;
        synchronized (state) {
            if (listener == null) {
                failure = publishFatalFailure(FailStops.mergeFailure(failure, new IllegalStateException(
                        "A5 MAIN handoff lost its play-listener identity")));
            } else {
                // Do not replay the old island prefix in a private side loop. Moving
                // it to the front of the one listener-lifetime boundary queue makes
                // continuations and routed /player mutations share one causal FIFO;
                // the routing edge below then selects only its exact Main prefix.
                try {
                    prependMainIngressLocked(state, listener, packets);
                } catch (Throwable cleanup) {
                    failure = publishFatalFailure(FailStops.mergeFailure(failure, cleanup));
                }
            }

            boolean publishedMain = false;
            try {
                if (!state.session.finishMainHandoff(handoff)) {
                    throw new IllegalStateException(
                            "A5 MAIN handoff could not publish its final MAIN owner");
                }
                publishedMain = true;
                TrackingTopologyGap candidate = state.trackingTopologyGap;
                if (candidate != null) {
                    if (candidate.state != state
                            || candidate.player != player
                            || candidate.listener != listener
                            || candidate.tracker != state.trackingPublication.tracker()
                            || candidate.sessionEpoch
                            != handoff.oldOwner().sessionEpoch()) {
                        throw new IllegalStateException(
                                "A5 MAIN handoff crossed its topology-gap receipt");
                    }
                    topologyGap = candidate;
                }
                clearTrackingPublicationBindingLocked(state);
            } catch (Throwable cleanup) {
                failure = publishFatalFailure(FailStops.mergeFailure(failure, cleanup));
            }

            if (failure != null) {
                // Closing MAIN_DRAINING is mandatory ownership cleanup; arming an
                // ingress task, disconnect body or entity fallback is not. Keep the
                // admission cut closed until the outer continuation publishes fatal.
                state.eligible = false;
                state.lifecycleInvalidated = true;
            }

            boolean terminalDisconnect = false;
            if (failure == null && publishedMain && state.mainDisconnectPending
                    && state.deferredPhysicalDisconnect == null && listener != null) {
                try {
                    if (!terminalizeMainListenerLocked(state, listener)) {
                        throw new IllegalStateException(
                                "A5 handoff could not close a pending disconnect");
                    }
                    terminalDisconnect = true;
                } catch (Throwable cleanup) {
                    // Accepted routed work reports a fail-stop only after the helper
                    // has published DISCONNECTED and cleaned every admission marker.
                    terminalDisconnect = state.session.view().phase()
                            == IslandPlayerTurnSession.Phase.DISCONNECTED;
                    failure = publishFatalFailure(FailStops.mergeFailure(failure, cleanup));
                }
            }

            if (failure == null && !terminalDisconnect) {
                state.eligible = false;
                boolean publishEntityFallback = scheduleEntityTick
                        || state.fallbackEntityAfterHandoff;
                state.lifecycleInvalidated = false;
                state.auditedLifecycleMutationPending = false;
                state.hardLifecycleExitPending = false;
                state.deathLateLifecycleEpoch = -1L;
                state.fallbackEntityAfterHandoff = false;

                if (publishedMain && listener != null) {
                    if (publishEntityFallback) {
                        // Convert the legacy lifecycle replacement request into the
                        // same ordered E envelope used by autonomous cadence.  From
                        // here on no boolean represents an owed vanilla body.
                        try {
                            // FIX11 c4 (item 2): a listener tick Main's connection tick of this
                            // tick skipped runs right behind this entity body.
                            enqueueOwedBodyLocked(state, listener, listener.player, APPEND_FALLBACK_MARKER);
                        } catch (Throwable cleanup) {
                            failure = publishFatalFailure(FailStops.mergeFailure(failure, cleanup));
                        }
                    }
                    if (failure == null && !state.mainIngress.isEmpty()) {
                        // A real lifecycle/body fallback keeps the whole detached
                        // queue on Main. A packet-policy-only handoff drains through
                        // every already-accepted Main boundary (including older I
                        // entries before it), then returns the wholly island-safe
                        // remainder to the next autonomous attachment.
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
        if (topologyGap != null) {
            IslandEntityTracking.finishTopologyGapPublicationOnMain(topologyGap);
        }
    }

    /**
     * Re-check one retained gap receipt after an ordered Main prefix completes.
     * The tracker-side helper owns the authoritative readiness check under the
     * canonical tracker -> PlayerState edge.
     */
    private static void finishReadyTrackingTopologyGap(PlayerState state) {
        TrackingTopologyGap receipt;
        synchronized (state) {
            receipt = state.trackingTopologyGap;
        }
        if (receipt != null) {
            IslandEntityTracking.finishTopologyGapPublicationOnMain(receipt);
        }
    }

    private static boolean isMainHandoffPhase(IslandPlayerTurnSession.Phase phase) {
        return phase == IslandPlayerTurnSession.Phase.MAIN_HANDOFF
                || phase == IslandPlayerTurnSession.Phase.MAIN_DRAINING;
    }

    private static boolean isEnteredPlayerBodyPhase(
            IslandPlayerTurnSession.Phase phase) {
        return phase == IslandPlayerTurnSession.Phase.EARLY_RUNNING
                || phase == IslandPlayerTurnSession.Phase.EARLY_DONE
                || phase == IslandPlayerTurnSession.Phase.LATE_RUNNING;
    }

    private static void clearTrackingPublicationBindingLocked(PlayerState state) {
        if (!Thread.holdsLock(state)) {
            throw new IllegalStateException(
                    "A5 tracking binding cleanup without state lock");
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

    static boolean isIslandListenerOwnedPhase(
            IslandPlayerTurnSession.Phase phase) {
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
     * Vanilla's BlockableEventLoop logs ordinary task exceptions and continues.
     * Publish the exact primary into Fabrolia's first-wins server-fatal slot before
     * rethrowing so the physical tick boundary cannot treat this as a skipped task.
     */
    static Throwable publishFatalFailure(Throwable primary) {
        if (primary == null) {
            return new NullPointerException("A5 fatal failure is required");
        }
        return RegionScheduler.publishFatalAndSelectWinner(primary);
    }

    private static void runFailStopMainTask(Runnable task) {
        try {
            RegionScheduler.runSuccessBodyIfHealthy(task);
        } catch (Throwable failure) {
            FailStops.rethrow(publishFatalFailure(failure));
        }
    }

    /**
     * Vanish publishes its active listener player at tick HEAD and removes it only at
     * RETURN. An exceptional A5 listener turn still has to clean that published
     * state before the original failure is propagated to the fail-stop boundary;
     * do the exact missing cleanup without linking the optional mod on normal paths.
     */
    private static Throwable cleanupKnownListenerFailureState(ServerPlayer player,
                                                              Throwable primary) {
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
