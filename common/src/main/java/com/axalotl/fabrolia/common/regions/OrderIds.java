package com.axalotl.fabrolia.common.regions;

import java.lang.ref.WeakReference;

import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.attribute.EnvironmentAttribute;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.attribute.EnvironmentAttributeSystem;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.BlockEventData;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.ticks.ScheduledTick;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Optional island-unit order metadata. Real IDs and native scheduler ordering are unchanged.
 *
 * <p>Venues. Only an entity constructed by the coordinator of a running island unit, or by a
 * worker holding a member claim in that unit's joined parallel entity window, gets a record and
 * later an order ID. Allocations on physical Main (commands, the global lane, joins, routed
 * island bodies under a fence), on the flat tick pool, on chunk/IO/helper threads and on a
 * detached helper that carries only a routing region get no record: they keep the real ID and
 * consume no rank. Entities created by {@code EntityType.create} with reason LOAD on a region
 * worker are excluded the same way. A pending item reads its native ID at the movement gate
 * (nothing latched); from the first read after ranking it reads its order ID. A unit still
 * pending at the ninth item tick of one of its items fails. A rejected or expired unit uses
 * native IDs for life.
 *
 * <p>Order IDs replace the placement of ranked allocations in a slot. Native gaps without
 * an eligible record keep their width. Consecutive units of an island in one slot share
 * an anchor. Across slots an island's group carries the phase shift of its last ranked
 * allocation, so consecutive items keep their native step; an item that read its gate before
 * ranking, a failed unit or slots ranked out of order restart it. Each receipt atomically
 * preserves every decision it already made.
 *
 * <p>Scheduled ticks. The tag is transient metadata on the in-memory tick. A tick unpacked from
 * a saved chunk ({@code SavedTick.unpack}) or built directly starts untagged; it orders before
 * tagged ticks of the same phase and priority, by native sub-tick order among untagged ticks.
 * After a save and reload a build can therefore rank differently against another island in
 * the first G that runs the reloaded ticks. The four in-memory copy routes keep the tag.
 *
 * <p>With Main-clock pacing and detector write landing, a slot is a logical game tick. A delayed
 * island can still publish to its original slot while it is open. Closed slots fall back to native
 * IDs. Daylight detectors use inputs Main published for the matching game tick. The legacy wall-slot
 * clock keeps its earlier snapshot and early-reader rules.
 *
 * <p>Topology. A split fragment, a merge survivor and a new island rank like any island: by
 * round, then phase key. A unit admitted in the slot of its predecessors' last unit is that
 * area's next tick there and takes the round after theirs.
 */
public final class OrderIds {
    private static final Logger LOGGER = LoggerFactory.getLogger("fabrolia");
    /** A constant for the JIT: with the switch off, every guarded use outside the optional mixins folds away. */
    public static final boolean ENABLED = Boolean.parseBoolean(System.getProperty("fabrolia.orderIds", "true"));
    private static final boolean SLOT_DETECTORS =
            Boolean.parseBoolean(System.getProperty("fabrolia.orderIdSlotDetectors", "true"));
    public static final long USE_LEGACY_DETECTOR = -1;
    public static final long SKIP_DETECTOR = -2;

    private static boolean logicalOrderClock() {
        return MainClock.ENABLED && LandingGate.DETECTORS;
    }

    static boolean slotDetectors() {
        return SLOT_DETECTORS;
    }
    private static final boolean TRACE = Boolean.getBoolean("fabrolia.orderIdTrace");
    public static final int HEAD = 0;
    public static final int BLOCK_TICKS = 1;
    public static final int FLUID_TICKS = 2;
    public static final int CHUNKS = 3;
    public static final int BLOCK_EVENTS = 4;
    public static final int ENTITIES = 5;
    public static final int BLOCK_ENTITIES = 6;
    public static final int TAIL = 7;

    private static final ThreadLocal<Execution> EXECUTION = ThreadLocal.withInitial(Execution::new);

    public interface IslandAccess {
        IslandState fabrolia$islandOrder();
    }

    public interface LevelAccess {
        LevelState fabrolia$levelOrder();
    }

    public interface EnvironmentAccess {
        boolean fabrolia$isOrderAttributePositional(EnvironmentAttribute<?> attribute);
    }

    public interface EntityAccess {
        long fabrolia$entityTickOrder();

        void fabrolia$entityTickOrder(long order);
    }

    public interface ItemAccess {
        void fabrolia$setItemOrder(ItemOrderPhase receipt);
    }

    public interface BlockEventAccess {
        int fabrolia$depthAt(long slot);
        void fabrolia$setDepth(long slot, int depth);
    }

    public static final class IslandState {
        private final TickOrderKey.Sequence schedule = new TickOrderKey.Sequence();
        private long previousSlot = -1;
        private long previousRound;
        private long sequence;
        // The slot of the predecessors' last unit at the latest topology cut, and the round
        // this island's next unit takes if it lands there.
        private long topologySlot = -1;
        private long topologyRound;
        private OrderIdResolver.Unit unit;
        private volatile boolean active;
        private volatile boolean parallel;
        private int phase;
        /** Write landing state of this island. */
        final LandingGate.Island landing = new LandingGate.Island();

        void sealUnit(OrderIdResolver resolver) {
            if (unit == null) return;
            resolver.seal(unit);
            if (unit instanceof IslandUnit old) old.sealed();
            unit = null;
        }

        void enterTopology(OrderIdResolver resolver, long slot, long round) {
            // A scheduled HOLD can retain a partial unit at this safe point.
            // That prefix belongs to the old shape and has no further publishers.
            sealUnit(resolver);
            topologySlot = slot;
            topologyRound = round;
        }

        /** The earliest slot this island's next unit may take. */
        long floor() {
            return Math.max(previousSlot, topologySlot);
        }

        /** The round this island's next unit takes in {@code slot}. */
        long nextRound(long slot) {
            long round = previousSlot >= 0 && slot == previousSlot ? previousRound + 1 : 0;
            return slot == topologySlot ? Math.max(round, topologyRound) : round;
        }

        void admitted(OrderIdResolver.Unit admitted) {
            if (admitted.slot >= previousSlot) {
                previousSlot = admitted.slot;
                previousRound = admitted.repeat;
            }
            sequence++;
            unit = admitted;
        }
    }

    public static final class LevelState {
        private final int dimension;
        private final OrderIdResolver.LevelToken token;
        private final DetectorOrderClock detector;
        /** Last game tick whose detector inputs this level published (write landing, W4). */
        private volatile long publishedTick = Long.MIN_VALUE;

        private LevelState(int dimension, ServerLevel level, OrderIdResolver.LevelToken token) {
            this.dimension = dimension;
            this.token = token;
            detector = SLOT_DETECTORS && !((EnvironmentAccess) level.environmentAttributes())
                    .fabrolia$isOrderAttributePositional(EnvironmentAttributes.SUN_ANGLE)
                    ? new DetectorOrderClock() : null;
        }
    }

    private static final class Execution {
        ScheduledTick<?> tick;
        BlockEventData blockEvent;
        DetectorScope detector;
        boolean loading;
        long source = Long.MAX_VALUE;
    }

    public record DetectorScope(EnvironmentAttributeSystem environment, BlockPos pos,
                                DetectorOrderClock.Sample sample) {}

    // Covers the standard region and flat tick pools plus Main.
    private final OrderIdResolver resolver =
            new OrderIdResolver(2 * Math.max(64, Runtime.getRuntime().availableProcessors()) + 1);
    // A surviving worker must not retain an old server's queue on shutdown.
    static final class Producer {
        private WeakReference<OrderIdResolver.Lane> lane;
        private long attemptedCut = -1;

        OrderIdResolver.Lane get(OrderIdResolver resolver) {
            OrderIdResolver.Lane current = lane == null ? null : lane.get();
            if (current != null) return current;
            long cut = resolver.cut();
            if (attemptedCut == cut) return null;
            attemptedCut = cut;
            current = resolver.register(Thread.currentThread());
            if (current != null) lane = new WeakReference<>(current);
            return current;
        }
    }

    /** An island unit that reports a retired or merged-away island to Main's slot closing. */
    static final class IslandUnit extends OrderIdResolver.Unit {
        // Cleared once the unit seals or its island is seen retired, so a receipt that
        // outlives the island does not keep the island object alive.
        private volatile IslandRegistry.PIsland island;

        IslandUnit(long slot, int dimension, IslandRegistry.PIsland island, long sequence,
                   OrderIdResolver.LevelToken level) {
            super(slot, dimension, island.id, sequence, level);
            this.island = island;
        }

        @Override
        boolean abandoned() {
            IslandRegistry.PIsland current = island;
            if (current == null || !current.retired) return false;
            island = null;
            return true;
        }

        void sealed() {
            island = null;
        }

        @Override
        boolean fail() {
            // A unit that fails unsealed (expiry, a full ring, a refused admission) is replaced
            // on retry and never seals; its items' receipts must not keep the island alive.
            boolean failed = super.fail();
            if (failed) island = null;
            return failed;
        }
    }

    private final ThreadLocal<Producer> producer = ThreadLocal.withInitial(Producer::new);
    private final OrderSlotClock clock = new OrderSlotClock();
    // The write landing gate of this server, installed while it runs.
    private final LandingGate landing = LandingGate.ENABLED
            ? new LandingGate(new LandingGate.ServerEnv(clock)) : null;

    public OrderIds() {
        if (landing != null) LandingGate.install(landing);
    }
    // The tick period read at the head of processPacketsAndTick, before queued packets can
    // run /tick rate: the period that advanced nextTickTimeNanos for this frame.
    private long frameNanosPerTick;
    // Physical Main only.
    private int nextDimension;

    private static OrderIds of(MinecraftServer server) {
        return ((OrderIdServerAccess) server).fabrolia$orderIds();
    }

    public static String diagnostics(MinecraftServer server) {
        if (!(server instanceof OrderIdServerAccess access)) return "orderIds=false disabled";
        var stats = access.fabrolia$orderIds().resolver.stats();
        return "orderIds=true records=" + stats.records() + " lateRecords=" + stats.lateRecords()
                + " pendingSkips=" + stats.pendingSkips() + " forcedCloses=" + stats.forcedCloses()
                + " dropped=" + stats.dropped() + " expiredGroups=" + stats.expiredGroups()
                + " rejectedProducers=" + stats.rejectedProducers() + " deferredFrames=" + stats.deferredFrames() + " pending=" + stats.pending()
                + " producers=" + stats.producers() + " abandonedUnits=" + stats.abandonedUnits()
                + " phaseAlignedUnits=" + stats.phaseAlignedUnits() + " phaseConflicts=" + stats.phaseConflicts()
                + " movedRecords=" + stats.movedRecords()
                + LandingGate.diagnostics() + CouplingGroups.diagnostics()
                + CommandState.diagnostics() + BirthClock.diagnostics() + IslandTickUnit.catchUpDiagnostics()
                + MainClock.diagnostics() + PlayerTickOrder.diagnostics() + FreshBlockEntities.diagnostics()
                + NewlyTickingChunks.diagnostics();
    }

    public static LevelState registerLevel(ServerLevel level) {
        OrderIds ids = of(level.getServer());
        return new LevelState(ids.nextDimension++, level, ids.resolver.levelToken());
    }

    public static void closeLevel(ServerLevel level) {
        LevelState state = ((LevelAccess) level).fabrolia$levelOrder();
        if (state != null && !state.token.closed()) {
            of(level.getServer()).resolver.closeLevel(state.token);
        }
    }

    public void stop() {
        if (landing != null) LandingGate.uninstall(landing);
        resolver.stop();
        producer.remove();
        EXECUTION.remove();
    }

    /** Physical Main, at the head of processPacketsAndTick. */
    public void captureTickRate(long nanosPerTick) {
        frameNanosPerTick = nanosPerTick;
    }

    /** Physical Main publishes clocks together before the frame admits units. */
    public void beginWallTick(MinecraftServer server, boolean sprinting) {
        long deadline = server.getNextTickTime();
        if (!sprinting) deadline -= frameNanosPerTick;
        clock.publish(deadline, sprinting, server.getTickCount(), frameNanosPerTick, System.nanoTime());
        if (debugParkFrames > 0) debugPark();
    }

    // Fault injection, physical Main only (regions debug slowmain).
    private int debugParkFrames;
    private long debugParkNanos;

    /**
     * Makes each of the next {@code frames} Main frames {@code millis} longer. Main parks inside
     * its frame holding no claim, so islands keep their own rate while Main is slow.
     */
    public static void debugSlowMain(MinecraftServer server, int millis, int frames) {
        requireDebugMain(RegionalPlayerEntityTicksV2.isPhysicalServerThread(server));
        OrderIds ids = of(server);
        ids.debugParkFrames = frames;
        ids.debugParkNanos = millis * 1_000_000L;
    }

    static void requireDebugMain(boolean physicalMain) {
        if (!physicalMain) throw new IllegalStateException("slowmain must be armed on the server thread");
    }

    private void debugPark() {
        debugParkFrames--;
        long until = System.nanoTime() + debugParkNanos;
        while (System.nanoTime() < until) java.util.concurrent.locks.LockSupport.parkNanos(20_000L);
    }

    public void finishWallTick() {
        if (logicalOrderClock()) {
            long publishedTick = MainClock.tick();
            if (publishedTick != Long.MIN_VALUE) resolver.advance(publishedTick);
            return;
        }
        // Close against the wall slot at the end of the frame: an island admits no slot more
        // than two behind the wall slot it reads, so nothing closed here can still be admitted.
        resolver.advance(clock.frame().wallSlot(System.nanoTime()));
    }

    private static IslandState state(IslandRegistry.PIsland island) {
        return ((IslandAccess) (Object) island).fabrolia$islandOrder();
    }

    /** The write landing state of {@code island}. */
    static LandingGate.Island landing(IslandRegistry.PIsland island) {
        return state(island).landing;
    }

    /** Write landing: the last tick whose detector sample {@code level} published (MAX without slots). */
    static long detectorTick(ServerLevel level) {
        LevelState state = level == null ? null : ((LevelAccess) level).fabrolia$levelOrder();
        return state == null || state.detector == null ? Long.MAX_VALUE : state.publishedTick;
    }

    static void levelPublishedTick(ServerLevel level, long tick) {
        LevelState state = ((LevelAccess) level).fabrolia$levelOrder();
        if (state != null) state.publishedTick = tick;
    }

    /**
     * FIX11 c2 (B), called by the base function-manager mixin around its tick-tag window: the
     * Main-resident {@code #tick} roots of this tick land as a head write. A no-op without order IDs
     * (the gate class is not touched) or without an installed gate.
     */
    public static void functionTickBegins(boolean residentRoots) {
        if (ENABLED) LandingGate.functionTickBegins(residentRoots);
    }

    /** FIX11 c2 (B): the function tick ended (pair of {@link #functionTickBegins}). */
    public static void functionTickEnds() {
        if (ENABLED) LandingGate.functionTickEnds();
    }

    /** Order-ID mixin: the deadline of a completing unit the landing gate held or pulled keeps its phase. */
    public static long keepLandingPhase(IslandRegistry.PIsland island, long next, long end, long tickNanos,
                                        boolean chain) {
        return LandingGate.keepPhase(state(island).landing, island.nextDeadlineNanos, next, end, tickNanos, chain);
    }

    /**
     * FIX11 c3 (A), order-ID mixin: the deadline after the unit of tick {@code completed}. With the
     * Main clock it follows Main's tick grid ({@link MainClock#deadlineAfter}); a chained unit (a rate
     * session) keeps {@code next}. Without it, {@link #keepLandingPhase}.
     */
    public static long completionDeadline(IslandRegistry.PIsland island, long completed, long next, long end,
                                          long tickNanos, boolean chain) {
        if (MainClock.ENABLED && !chain) {
            // The published tick is an upper bound, not permission to accelerate
            // a slower island (including a slower cross-dimension pair).
            if (tickNanos > TemporalControl.globalIslandTargetNanos) return next;
            long kept = MainClock.deadlineAfter(completed, Long.MIN_VALUE);
            if (kept != Long.MIN_VALUE) return kept;
        }
        return keepLandingPhase(island, next, end, tickNanos, chain);
    }

    /**
     * FIX11 c3 (A): islands are paced by Main's game time (no wall-clock catch-up, no missed ticks),
     * once Main published a tick.
     */
    public static boolean islandsOnMainClock() {
        return ENABLED && MainClock.ENABLED && MainClock.tick() != Long.MIN_VALUE;
    }

    /**
     * A HOLD retries the same logical step and keeps its unit while that unit can still rank.
     * A unit that failed meanwhile (rejected admission, full ring, forced close at MAX_AGE) is
     * replaced, so the retried step's constructions are not dropped into a failed unit.
     */
    static boolean retainedOnRetry(OrderIdResolver.Unit unit) {
        return unit != null && unit.state() == OrderIdResolver.State.PENDING;
    }

    public static void beginIslandUnit(IslandRegistry.PIsland island, long startNanos) {
        var ids = of(island.level.getServer());
        IslandState state = state(island);
        if (!retainedOnRetry(state.unit)) {
            LevelState level = ((LevelAccess) island.level).fabrolia$levelOrder();
            var lane = ids.producer.get().get(ids.resolver);
            var unit = ids.admitIsland(island, state, level, lane, startNanos);
            if (unit.rejected && !logicalOrderClock()) {
                // A worker can be paused between choosing a slot and publishing its marker.
                // Re-read the clock and the floor once. A second late attempt stays native.
                unit = ids.admitIsland(island, state, level, lane, startNanos);
            }
            state.admitted(unit);
        }
        state.phase = HEAD;
        state.active = true;
    }

    private IslandUnit admitIsland(IslandRegistry.PIsland island, IslandState state, LevelState level,
                                   OrderIdResolver.Lane lane, long startNanos) {
        boolean logical = logicalOrderClock();
        long slot;
        if (logical) {
            slot = island.domain.unitGameTime;
        } else {
            var frame = clock.frame();
            long deadline = island.nextDeadlineNanos;
            slot = frame == null ? 0 : frame.islandSlot(state.floor(),
                    deadline == 0 ? startNanos : deadline, System.nanoTime());
            slot = resolver.admissibleSlot(slot);
        }
        var unit = new IslandUnit(slot, level.dimension, island, state.sequence, level.token);
        unit.repeat = state.nextRound(slot);
        // A topology change can carry a later slot from a predecessor. Leave this unit native
        // instead of mixing allocations from two game ticks into the same order slot.
        if (logical && slot < state.floor()) unit.fail();
        else resolver.admit(lane, unit);
        return unit;
    }

    /** Called under the existing topology quiesce claims, before the new owners are armed. */
    public static void topologyChanged(IslandRegistry.PIsland survivor, IslandRegistry.PIsland[] others,
                                       boolean merge) {
        if (survivor == null || survivor.level == null) return;
        var states = new IslandState[others.length];
        for (int i = 0; i < others.length; i++) states[i] = others[i] == null ? null : state(others[i]);
        inheritDetector(state(survivor), states);
        cutTopology(of(survivor.level.getServer()).resolver, state(survivor), states, merge);
    }

    /** Every successor of a topology change keeps a detector flag of any predecessor (write landing, W4). */
    static void inheritDetector(IslandState survivor, IslandState[] others) {
        long seen = survivor.landing.detectorSeen;
        for (var other : others) if (other != null) seen = Math.max(seen, other.landing.detectorSeen);
        if (seen == 0) return;
        survivor.landing.detectorSeen = seen;
        for (var other : others) if (other != null) other.landing.detectorSeen = seen;
    }

    /**
     * A merge's predecessors are the survivor and the absorbed islands; a split's is the survivor,
     * whose successors are itself and the fragments. Every successor's next unit lands no earlier
     * than the predecessors' last slot and, there, after every round they used.
     */
    static void cutTopology(OrderIdResolver resolver, IslandState survivor, IslandState[] others, boolean merge) {
        long floor = survivor.floor();
        if (merge) {
            for (var other : others) if (other != null) floor = Math.max(floor, other.floor());
        }
        long round = survivor.nextRound(floor);
        for (var other : others) {
            if (other == null) continue;
            if (merge) {
                round = Math.max(round, other.nextRound(floor));
                other.sealUnit(resolver);
            } else {
                other.enterTopology(resolver, floor, round);
            }
        }
        survivor.enterTopology(resolver, floor, round);
    }

    public static void endIslandBody(IslandRegistry.PIsland island) {
        IslandState state = state(island);
        state.active = false;
        state.parallel = false;
    }

    /** Called at the existing success commit, under the unit claim, after members join. */
    public static void completeIslandUnit(IslandRegistry.PIsland island) {
        state(island).sealUnit(of(island.level.getServer()).resolver);
    }

    public static void phase(int phase, boolean parallel) {
        if (!(Thread.currentThread() instanceof RegionWorkerThread worker)) return;
        EpochDomain domain = worker.currentDomain;
        if (domain == null || domain.owner == null) return;
        IslandState state = state(domain.owner);
        state.phase = phase;
        state.parallel = parallel;
    }

    /** A claimed member takes precedence if a coordinator helps another region. */
    private static IslandRegistry.PIsland currentIsland(ServerLevel level) {
        if (!(Thread.currentThread() instanceof RegionWorkerThread worker)) return null;
        Region region = worker.currentRegion;
        EpochDomain domain = region == null ? worker.currentDomain : region.domain;
        if (domain == null) return null;
        IslandRegistry.PIsland island = domain.owner;
        if (island == null || island.level != level) return null;
        IslandState state = state(island);
        if (!state.active) return null;
        if (domain == worker.currentDomain) return island;
        // A claimed member body is joined by the unit barrier. Detached
        // help work is auxiliary, even when it carries a routing region.
        return state.parallel && region != null && region.currentWorker() == worker ? island : null;
    }

    public static ScheduledTick<?> enterScheduled(ScheduledTick<?> tick) {
        Execution execution = EXECUTION.get();
        ScheduledTick<?> previous = execution.tick;
        execution.tick = tick;
        return previous;
    }

    public static void leaveScheduled(ScheduledTick<?> previous) {
        EXECUTION.get().tick = previous;
    }

    public static BlockEventData enterBlockEvent(BlockEventData event) {
        Execution execution = EXECUTION.get();
        BlockEventData previous = execution.blockEvent;
        execution.blockEvent = event;
        return previous;
    }

    public static void leaveBlockEvent(BlockEventData previous) {
        EXECUTION.get().blockEvent = previous;
    }

    public static void stampBlockEvent(ServerLevel level, BlockEventData event) {
        if (!logicalOrderClock()) return;
        BlockEventData parent = EXECUTION.get().blockEvent;
        if (parent == null) return;
        var island = currentIsland(level);
        if (island == null) return;
        long slot = state(island).unit.slot;
        int depth = ((BlockEventAccess) (Object) parent).fabrolia$depthAt(slot);
        ((BlockEventAccess) (Object) event).fabrolia$setDepth(slot, depth + 1);
    }

    public static boolean enterLoad() {
        Execution execution = EXECUTION.get();
        boolean previous = execution.loading;
        execution.loading = true;
        return previous;
    }

    public static void leaveLoad(boolean previous) {
        EXECUTION.get().loading = previous;
    }

    public static void tagScheduled(ServerLevel level, ScheduledTick<?> tick) {
        var island = currentIsland(level);
        if (island == null) return;
        IslandState state = state(island);
        long slot = state.unit.slot;
        var execution = EXECUTION.get();
        ScheduledTick<?> parent = execution.tick;
        TickOrderKey.Tag parentTag = parent == null ? null : scheduleTag(parent);
        int priority = parent == null ? 0 : parent.priority().ordinal();
        int age = parent == null ? TickOrderKey.MAX_AGE : TickOrderKey.age(slot, parentTag);
        long prefix = TickOrderKey.prefix(slot, state.phase, priority, age);
        int blockEventDepth = 0;
        long blockEventSlot = 0;
        if (execution.blockEvent != null) {
            blockEventDepth = ((BlockEventAccess) (Object) execution.blockEvent).fabrolia$depthAt(slot);
            blockEventSlot = slot;
        } else if (parentTag != null && parentTag.stamp().hasRecentBlockEvent(slot)) {
            blockEventDepth = parentTag.stamp().blockEventDepth();
            blockEventSlot = parentTag.stamp().blockEventSlot();
        }
        var stamp = new TickOrderKey.Stamp(prefix, state.unit.repeat,
                state.parallel ? tick.subTickOrder() : 0, blockEventDepth, blockEventSlot);
        if (!state.parallel) stamp = state.schedule.next(stamp);
        long source = parent == null ? sourceOrder(state) : parent.subTickOrder();
        ((ScheduledOrderAccess) (Object) tick).fabrolia$setScheduledOrder(
                new TickOrderKey.Tag(stamp, parentTag == null ? null : parentTag.stamp(), source));
    }

    public static void copyScheduleTag(ScheduledTick<?> source, ScheduledTick<?> target) {
        ((ScheduledOrderAccess) (Object) target).fabrolia$setScheduledOrder(scheduleTag(source));
    }

    private static TickOrderKey.Tag scheduleTag(ScheduledTick<?> tick) {
        return ((ScheduledOrderAccess) (Object) tick).fabrolia$scheduledOrderTag();
    }

    private static long sourceOrder(IslandState state) {
        if (state.phase != ENTITIES && state.phase != BLOCK_ENTITIES) return Long.MAX_VALUE;
        RegionWorkerThread worker = (RegionWorkerThread) Thread.currentThread();
        // currentIsland already authenticated this unit. A thief may be
        // coordinating a different island outside the joined member body.
        EpochDomain domain = worker.currentRegion == null ? worker.currentDomain : worker.currentRegion.domain;
        if (domain == null || domain.owner == null || state(domain.owner) != state) return Long.MAX_VALUE;
        return EXECUTION.get().source;
    }

    public static long enterSource(long source) {
        Execution execution = EXECUTION.get();
        long previous = execution.source;
        execution.source = source;
        return previous;
    }

    public static void leaveSource(long previous) {
        EXECUTION.get().source = previous;
    }

    public static void record(Entity entity, ServerLevel level, int realId) {
        // Main and detached helpers have no admitted island order. Their
        // allocations stay on the native ID lane, including normal disk IO.
        var island = currentIsland(level);
        if (island == null) return;
        Execution execution = EXECUTION.get();
        if (execution.loading) return;
        IslandState state = state(island);
        var unit = state.unit;
        OrderIds ids = of(level.getServer());
        var lane = ids.producer.get().get(ids.resolver);
        // A record that cannot rank fails its unit and leaves the item without a receipt:
        // it uses its native ID for life, the same as a FAILED receipt, without the object.
        if (lane == null) {
            unit.fail();
            ids.resolver.unregisteredDrop();
            return;
        }
        if (unit.state() != OrderIdResolver.State.PENDING || !lane.hasRoom()) {
            unit.fail();
            lane.drop();
            return;
        }
        ItemOrderPhase item = null;
        if (entity instanceof ItemAccess access) {
            item = new ItemOrderPhase(unit);
            access.fabrolia$setItemOrder(item);
        }
        ScheduledTick<?> tick = execution.tick;
        TickOrderKey.Tag tag = tick == null ? null : scheduleTag(tick);
        var key = tick == null
                ? new OrderIdResolver.Key(state.phase, 0, false, sourceOrder(state))
                : new OrderIdResolver.Key(state.phase, tick.priority().ordinal(), tag != null,
                        tag == null ? tick.subTickOrder() : tag.stamp().prefix(), 0, tag);
        var frame = TRACE ? ids.clock.frame() : null;
        var trace = frame == null ? null : new OrderIdResolver.AllocationTrace(System.nanoTime(),
                level.getGameTime(), frame.slot(), frame.serverTick(), island.nextDeadlineNanos);
        lane.append(new OrderIdResolver.Record(unit, item, realId, key, trace));
    }

    public static void expireItemOrder(ItemEntity entity, ItemOrderPhase item) {
        if (item.expire() && TRACE) {
            LOGGER.info("ORDER_ITEM_EXPIRE real={} tick={} nano={}",
                    entity.getId(), entity.tickCount, System.nanoTime());
        }
    }

    public static int movementOrderId(ItemEntity entity, ItemOrderPhase item, int realId) {
        long phase = item.read(realId, entity.tickCount);
        if ((phase & ItemOrderPhase.PENDING) != 0 && entity.level() instanceof ServerLevel level) {
            if (TRACE) LOGGER.info("ORDER_ITEM_PENDING real={} tick={}", realId, entity.tickCount);
            OrderIds ids = of(level.getServer());
            var lane = ids.producer.get().get(ids.resolver);
            if (lane == null) ids.resolver.unregisteredSkip();
            else lane.pendingSkip();
        }
        return (int) phase;
    }

    public static void publishDetector(ServerLevel level) {
        LevelState state = ((LevelAccess) level).fabrolia$levelOrder();
        DetectorOrderClock clock = state.detector;
        if (clock == null || state.token.closed()) return;
        long wallTime = IslandClock.wallTime(level);
        boolean logical = logicalOrderClock();
        if (logical && DetectorOrderClock.logicalEpoch(wallTime) < 0) return;
        var frame = logical ? null : of(level.getServer()).clock.frame();
        if (!logical && frame == null) return;
        var environment = level.environmentAttributes();
        int darkness = level.getSkyDarken();
        // With no positional layer, the sampler ignores the location and
        // uses the same dimension/time inputs as the vanilla positional call.
        float angle = environment.getValue(EnvironmentAttributes.SUN_ANGLE, (Vec3) null, null);
        var inputs = new DetectorOrderClock.Sample(level.getDefaultClockTime(), angle, darkness);
        if (logical) {
            clock.publishLogicalFrame(wallTime, inputs);
        } else {
            // Stamp when the inputs are available. A long Main frame may have crossed a boundary.
            clock.publishMainFrame(frame.wallSlot(System.nanoTime()), frame.slot(), wallTime, inputs);
        }
    }

    public static long detectorEpoch(ServerLevel level) {
        var detector = ((LevelAccess) level).fabrolia$levelOrder().detector;
        if (!SLOT_DETECTORS || detector == null) return USE_LEGACY_DETECTOR;
        var island = currentIsland(level);
        if (island == null) return USE_LEGACY_DETECTOR;
        var order = state(island);
        // Write landing: this island holds a daylight detector, so it waits for detector samples (W4).
        if (LandingGate.DETECTORS) order.landing.detectorSeen = island.nextDeadlineNanos;
        if (logicalOrderClock()) {
            long epoch = DetectorOrderClock.logicalEpoch(island.domain.unitGameTime);
            return epoch < 0 ? SKIP_DETECTOR : epoch;
        }
        return detector.epochAt(order.unit.slot);
    }

    public static DetectorOrderClock.Sample detectorSample(ServerLevel level, long epoch) {
        var detector = ((LevelAccess) level).fabrolia$levelOrder().detector;
        return logicalOrderClock() ? detector.logicalSample(epoch) : detector.sample(epoch);
    }

    public static boolean needsExactDetectorSample() {
        return logicalOrderClock();
    }

    public static DetectorScope enterDetector(DetectorScope scope) {
        Execution execution = EXECUTION.get();
        var previous = execution.detector;
        execution.detector = scope;
        return previous;
    }

    public static DetectorOrderClock.Sample currentDetector(EnvironmentAttributeSystem environment, BlockPos pos) {
        DetectorScope scope = EXECUTION.get().detector;
        return scope != null && scope.environment == environment && scope.pos.equals(pos)
                ? scope.sample : null;
    }
}
