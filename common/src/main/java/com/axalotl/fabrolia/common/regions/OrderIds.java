package com.axalotl.fabrolia.common.regions;

import java.lang.ref.WeakReference;
import java.util.concurrent.locks.LockSupport;

import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.attribute.EnvironmentAttribute;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.attribute.EnvironmentAttributeSystem;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.ticks.ScheduledTick;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Optional island-unit order metadata; real IDs and native scheduler ordering are unchanged.
 * Only entities constructed by a running unit coordinator or joined parallel member (not Main,
 * flat/IO/helper threads, or LOAD) get records and order IDs; pending items read native IDs until
 * ranked, expire at the ninth item tick, and rejected/expired units stay native. Order IDs replace
 * ranked allocation placement in a slot, preserving native gap widths and carrying phase shift across
 * slots. Scheduled-tick tags are transient (reloaded ticks start untagged and order before tagged
 * ticks of the same phase/priority; in-memory copies keep the tag). Detectors in an epoch share one
 * sample (Main's last published input or the first island's live read); topology cuts pass slot/round floors.
 */
public final class OrderIds {
    private static final Logger LOGGER = LoggerFactory.getLogger("fabrolia");
    /** Constant for the JIT: with the switch off, guarded uses outside optional mixins fold away. */
    public static final boolean ENABLED = Boolean.parseBoolean(System.getProperty("fabrolia.orderIds", "true"));
    private static final boolean SLOT_DETECTORS =
            Boolean.parseBoolean(System.getProperty("fabrolia.orderIdSlotDetectors", "true"));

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

    /** Region workers cache this in a plain field to avoid per-entity-tick ThreadLocal lookups. */
    private static Execution execution() {
        return Thread.currentThread() instanceof RegionWorkerThread worker ? execution(worker) : EXECUTION.get();
    }

    private static Execution execution(RegionWorkerThread worker) {
        Execution execution = (Execution) worker.orderExecution;
        if (execution == null) worker.orderExecution = execution = new Execution();
        return execution;
    }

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

    public static final class IslandState {
        private final TickOrderKey.Sequence schedule = new TickOrderKey.Sequence();
        private long previousSlot = -1;
        private long previousRound;
        private long sequence;
        // Predecessors' last slot at the latest topology cut, and the round taken if landing there.
        private long topologySlot = -1;
        private long topologyRound;
        private OrderIdResolver.Unit unit;
        // On Main's clock: game tick the unit ranks and reads detectors in, fixed at admission.
        private long unitTick;
        // Only successful units count. A retained HOLD or an admission alone cannot service a boundary.
        long lastCompletedUnitTick = Long.MIN_VALUE;
        private volatile boolean active;
        private volatile boolean parallel;
        private int phase;
        final LandingGate.Island landing = new LandingGate.Island();

        void sealUnit(OrderIdResolver resolver) {
            if (unit == null) return;
            resolver.seal(unit);
            if (unit instanceof IslandUnit old) old.sealed();
            unit = null;
        }

        void enterTopology(OrderIdResolver resolver, long slot, long round) {
            // A scheduled HOLD can retain a partial unit from the old shape; seal it.
            sealUnit(resolver);
            topologySlot = slot;
            topologyRound = round;
        }

        long floor() {
            return Math.max(previousSlot, topologySlot);
        }

        long nextRound(long slot) {
            long round = previousSlot >= 0 && slot == previousSlot ? previousRound + 1 : 0;
            return slot == topologySlot ? Math.max(round, topologyRound) : round;
        }

        void admitted(OrderIdResolver.Unit admitted) {
            previousSlot = admitted.slot;
            previousRound = admitted.repeat;
            sequence++;
            unit = admitted;
        }
    }

    public static final class LevelState {
        private final int dimension;
        private final OrderIdResolver.LevelToken token;
        private final DetectorOrderClock detector;
        /** Last game tick whose detector inputs this level published. */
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
        final Producer producer = new Producer();
        ScheduledTick<?> tick;
        DetectorScope detector;
        boolean loading;
        long source = Long.MAX_VALUE;
    }

    public record DetectorScope(EnvironmentAttributeSystem environment, BlockPos pos,
                                DetectorOrderClock.Sample sample) {}

    // Covers the standard region and flat tick pools plus Main.
    private final OrderIdResolver resolver =
            new OrderIdResolver(2 * Math.max(64, Runtime.getRuntime().availableProcessors()) + 1);
    // Weakly references the lane so a surviving worker does not retain a stopped server's queue.
    static final class Producer {
        private WeakReference<OrderIdResolver.Lane> lane;
        private long attemptedCut = -1;

        OrderIdResolver.Lane get(OrderIdResolver resolver) {
            if (Thread.currentThread() instanceof RegionWorkerThread worker) {
                // The owner waits for this continuation. Its producer still has just one writer.
                var producer = worker.mobTurn == null ? worker : worker.mobTurn.orderedProducer(worker);
                return execution(producer).producer.getFor(resolver, producer);
            }
            return getFor(resolver, Thread.currentThread());
        }

        private OrderIdResolver.Lane getFor(OrderIdResolver resolver, Thread carrier) {
            OrderIdResolver.Lane current = lane == null ? null : lane.get();
            if (current != null) return current;
            long cut = resolver.cut();
            if (attemptedCut == cut) return null;
            attemptedCut = cut;
            current = resolver.register(carrier);
            if (current != null) lane = new WeakReference<>(current);
            return current;
        }
    }

    /** Island unit that reports a retired or merged-away island to Main's slot closing. */
    static final class IslandUnit extends OrderIdResolver.Unit {
        // Cleared on seal, retirement, or failure so long-lived receipts do not retain the island.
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
            boolean failed = super.fail();
            if (failed) island = null;
            return failed;
        }
    }

    private final ThreadLocal<Producer> producer = ThreadLocal.withInitial(Producer::new);
    private final OrderSlotClock clock = new OrderSlotClock();
    private final LandingGate landing = LandingGate.ENABLED
            ? new LandingGate(new LandingGate.ServerEnv(clock)) : null;

    public OrderIds() {
        // Reset per server so an integrated server reopening a world starts from its own game time.
        MainClock.reset();
        if (landing != null) LandingGate.install(landing);
    }
    // Tick period read at processPacketsAndTick head before queued /tick rate packets.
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
                + MainClock.diagnostics() + PlayerTickOrder.diagnostics() + FreshBlockEntities.diagnostics() + OwedLight.diagnostics()
                + NewlyTickingChunks.diagnostics() + NetherPortalTransfers.diagnostics();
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
        if (Thread.currentThread() instanceof RegionWorkerThread worker) {
            worker.orderExecution = null;
        } else {
            EXECUTION.remove();
        }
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

    /** Parks Main for {@code millis} per frame without holding claims, for fault injection. */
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
        while (System.nanoTime() < until) LockSupport.parkNanos(20_000L);
    }

    public void finishWallTick() {
        long slot = closingSlot(MainClock.ENABLED, MainClock.tick(), clock.frame(), System.nanoTime());
        if (slot != Long.MIN_VALUE) resolver.advance(slot);
    }

    /**
     * Slot Main closes against at frame end: Main's published tick on Main's clock
     * ({@code Long.MIN_VALUE} before first publish), otherwise the wall slot.
     */
    static long closingSlot(boolean gameTicks, long mainTick, OrderSlotClock.Frame frame, long now) {
        return gameTicks ? mainTick : frame.wallSlot(now);
    }

    private static IslandState state(IslandRegistry.PIsland island) {
        return ((IslandAccess) (Object) island).fabrolia$islandOrder();
    }

    static LandingGate.Island landing(IslandRegistry.PIsland island) {
        return state(island).landing;
    }

    /** Last tick whose detector sample {@code level} published (MAX without slot detectors). */
    static long detectorTick(ServerLevel level) {
        LevelState state = level == null ? null : ((LevelAccess) level).fabrolia$levelOrder();
        return state == null || state.detector == null ? Long.MAX_VALUE : state.publishedTick;
    }

    static void levelPublishedTick(ServerLevel level, long tick) {
        LevelState state = ((LevelAccess) level).fabrolia$levelOrder();
        if (state != null) state.publishedTick = tick;
    }

    /** Function-manager mixin hook: Main-resident {@code #tick} roots land as a head write. */
    public static void functionTickBegins(boolean residentRoots) {
        if (ENABLED) LandingGate.functionTickBegins(residentRoots);
    }

    public static void functionTickEnds() {
        if (ENABLED) LandingGate.functionTickEnds();
    }

    /** Preserves deadline phase for a completing unit held or pulled by the landing gate. */
    public static long keepLandingPhase(IslandRegistry.PIsland island, long next, long end, long tickNanos,
                                        boolean chain) {
        return LandingGate.keepPhase(state(island).landing, island.nextDeadlineNanos, next, end, tickNanos, chain);
    }

    /** Deadline after completing {@code completed}: follows Main's grid unless chained, slower, or ahead. */
    public static long completionDeadline(IslandRegistry.PIsland island, long completed, long next, long end,
                                          long tickNanos, boolean chain) {
        if (MainClock.ENABLED && !chain) {
            if (tickNanos > TemporalControl.globalIslandTargetNanos) return next;
            // After a local sprint the due time on Main's grid lies far ahead; pacer checks after one period.
            if (MainClock.ranAhead(completed)) return next;
            long kept = MainClock.deadlineAfter(completed, Long.MIN_VALUE);
            if (kept != Long.MIN_VALUE) return kept;
        }
        return keepLandingPhase(island, next, end, tickNanos, chain);
    }

    /** True once Main has published a tick and islands are paced by Main's game time. */
    public static boolean islandsOnMainClock() {
        return ENABLED && MainClock.ENABLED && MainClock.tick() != Long.MIN_VALUE;
    }

    /** A HOLD retry reuses its unit only while still PENDING; a failed unit is replaced. */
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
            if (unit.rejected) {
                // Retry once in case the worker paused between slot selection and admission.
                unit = ids.admitIsland(island, state, level, lane, startNanos);
            }
            state.admitted(unit);
        }
        state.phase = HEAD;
        state.active = true;
    }

    private IslandUnit admitIsland(IslandRegistry.PIsland island, IslandState state, LevelState level,
                                   OrderIdResolver.Lane lane, long startNanos) {
        long deadline = island.nextDeadlineNanos;
        state.unitTick = gameTick(island.domain.unitGameTime, MainClock.tick());
        long slot = islandSlot(MainClock.ENABLED, clock.frame(), state.floor(), state.unitTick,
                deadline == 0 ? startNanos : deadline, System.nanoTime());
        slot = resolver.admissibleSlot(slot);
        var unit = new IslandUnit(slot, level.dimension, island, state.sequence, level.token);
        unit.repeat = state.nextRound(slot);
        resolver.admit(lane, unit);
        return unit;
    }

    /** Unit slot, never before {@code floor}: game tick on Main's clock, wall grid otherwise. */
    static long islandSlot(boolean gameTicks, OrderSlotClock.Frame frame, long floor, long gameTick,
                           long deadline, long now) {
        if (gameTicks) return Math.max(floor, gameTick);
        return frame == null ? 0 : frame.islandSlot(floor, deadline, now);
    }

    /** Clamped to Main's published tick so ungated (sprinting) islands share Main's tick in rounds. */
    static long gameTick(long unitGameTime, long mainTick) {
        return mainTick == Long.MIN_VALUE ? unitGameTime : Math.min(unitGameTime, mainTick);
    }

    /** Called under topology quiesce claims, before the new owners are armed. */
    public static void topologyChanged(IslandRegistry.PIsland survivor, IslandRegistry.PIsland[] others,
                                       boolean merge) {
        if (survivor == null || survivor.level == null) return;
        var states = new IslandState[others.length];
        for (int i = 0; i < others.length; i++) states[i] = others[i] == null ? null : state(others[i]);
        inheritDetector(state(survivor), states);
        cutTopology(of(survivor.level.getServer()).resolver, state(survivor), states, merge);
    }

    /** Propagates any predecessor's daylight-detector flag to all successors. */
    static void inheritDetector(IslandState survivor, IslandState[] others) {
        long seen = survivor.landing.detectorSeen;
        for (var other : others) if (other != null) seen = Math.max(seen, other.landing.detectorSeen);
        if (seen == 0) return;
        survivor.landing.detectorSeen = seen;
        for (var other : others) if (other != null) other.landing.detectorSeen = seen;
    }

    /** Successors land no earlier than predecessors' last slot and after all rounds used there. */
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
                // A split inherits the parent's clock. Merges keep the survivor's clock.
                other.lastCompletedUnitTick = survivor.lastCompletedUnitTick;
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

    /** Called at success commit, under the unit claim, after members join. */
    public static void completeIslandUnit(IslandRegistry.PIsland island) {
        var state = state(island);
        if (MainClock.ENABLED) state.lastCompletedUnitTick = state.unitTick;
        state.sealUnit(of(island.level.getServer()).resolver);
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
        // Detached help work is auxiliary even when carrying a routing region.
        return state.parallel && region != null && region.currentWorker() == worker ? island : null;
    }

    public static ScheduledTick<?> enterScheduled(ScheduledTick<?> tick) {
        Execution execution = execution();
        ScheduledTick<?> previous = execution.tick;
        execution.tick = tick;
        return previous;
    }

    public static void leaveScheduled(ScheduledTick<?> previous) {
        execution().tick = previous;
    }

    public static boolean enterLoad() {
        Execution execution = execution();
        boolean previous = execution.loading;
        execution.loading = true;
        return previous;
    }

    public static void leaveLoad(boolean previous) {
        execution().loading = previous;
    }

    public static void tagScheduled(ServerLevel level, ScheduledTick<?> tick) {
        var island = currentIsland(level);
        if (island == null) return;
        IslandState state = state(island);
        long slot = state.unit.slot;
        ScheduledTick<?> parent = execution().tick;
        TickOrderKey.Tag parentTag = parent == null ? null : scheduleTag(parent);
        int priority = parent == null ? 0 : parent.priority().ordinal();
        int age = parent == null ? TickOrderKey.MAX_AGE : TickOrderKey.age(slot, parentTag);
        long prefix = TickOrderKey.prefix(slot, state.phase, priority, age);
        long source = parent == null ? sourceOrder(state) : parent.subTickOrder();
        int wave = state.phase == BLOCK_EVENTS ? island.eventWave() : 0;
        var tag = state.parallel
                ? TickOrderKey.Tag.create(prefix, state.unit.repeat, tick.subTickOrder(), wave, parentTag, source)
                : state.schedule.next(prefix, state.unit.repeat, wave, parentTag, source);
        ((ScheduledOrderAccess) (Object) tick).fabrolia$setScheduledOrder(tag);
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
        // A thief may be coordinating a different island outside the joined member body.
        EpochDomain domain = worker.currentRegion == null ? worker.currentDomain : worker.currentRegion.domain;
        if (domain == null || domain.owner == null || state(domain.owner) != state) return Long.MAX_VALUE;
        return execution().source;
    }

    public static long enterSource(long source) {
        Execution execution = execution();
        long previous = execution.source;
        execution.source = source;
        return previous;
    }

    public static void leaveSource(long previous) {
        execution().source = previous;
    }

    public static void record(Entity entity, ServerLevel level, int realId) {
        var island = currentIsland(level);
        if (island == null) return;
        Execution execution = execution();
        if (execution.loading) return;
        IslandState state = state(island);
        var unit = state.unit;
        OrderIds ids = of(level.getServer());
        var lane = ids.producer.get().get(ids.resolver);
        // Unrankable records fail the unit and omit the receipt (native ID for life).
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
                ? new OrderIdResolver.Key(state.phase, 0, false,
                        state.phase == BLOCK_EVENTS ? island.eventWave() : sourceOrder(state))
                : new OrderIdResolver.Key(state.phase, tick.priority().ordinal(), tag != null,
                        tag == null ? tick.subTickOrder() : tag.prefix(), 0, tag);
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
        var frame = of(level.getServer()).clock.frame();
        if (frame == null) return;
        var environment = level.environmentAttributes();
        int darkness = level.getSkyDarken();
        // No positional layer (checked in LevelState): null pos matches the vanilla positional call.
        float angle = environment.getValue(EnvironmentAttributes.SUN_ANGLE, (Vec3) null, null);
        var inputs = new DetectorOrderClock.Sample(level.getDefaultClockTime(), angle, darkness);
        if (MainClock.ENABLED) {
            // Published before LandingGate.levelPublished exposes this tick to islands.
            clock.publishGameTick(IslandClock.wallTime(level), inputs);
        } else {
            clock.publishMainFrame(frame.wallSlot(System.nanoTime()), frame.slot(), IslandClock.wallTime(level), inputs);
        }
    }

    public static long detectorEpoch(ServerLevel level) {
        if (!SLOT_DETECTORS || ((LevelAccess) level).fabrolia$levelOrder().detector == null) return -1;
        var island = currentIsland(level);
        if (LandingGate.DETECTORS && island != null) state(island).landing.detectorSeen = island.nextDeadlineNanos;
        if (island == null) return -1;
        var detector = ((LevelAccess) level).fabrolia$levelOrder().detector;
        return detector.epochAt(detectorSlot(island));
    }

    /** Fixed at admission: Main may publish while an ungated island runs its unit. */
    private static long detectorSlot(IslandRegistry.PIsland island) {
        return MainClock.ENABLED ? state(island).unitTick : state(island).unit.slot;
    }

    /** With a {@link #detectorEpoch} only: does this unit open it? */
    public static boolean opensDetectorEpoch(ServerLevel level) {
        return ((LevelAccess) level).fabrolia$levelOrder().detector.opensEpoch(detectorSlot(currentIsland(level)));
    }

    public static boolean detectorDue(ServerLevel level, long last, long epoch) {
        if (last == DetectorOrderClock.memo(epoch)) return false;
        var island = currentIsland(level);
        var detector = ((LevelAccess) level).fabrolia$levelOrder().detector;
        return detector.dueInUnit(last, epoch, detectorSlot(island),
                MainClock.ENABLED ? state(island).lastCompletedUnitTick : Long.MIN_VALUE);
    }

    public static DetectorOrderClock.Sample detectorSample(ServerLevel level, long epoch) {
        return ((LevelAccess) level).fabrolia$levelOrder().detector.sample(epoch);
    }

    public static DetectorScope enterDetector(DetectorScope scope) {
        Execution execution = execution();
        var previous = execution.detector;
        execution.detector = scope;
        return previous;
    }

    public static DetectorOrderClock.Sample currentDetector(EnvironmentAttributeSystem environment, BlockPos pos) {
        DetectorScope scope = execution().detector;
        return scope != null && scope.environment == environment && scope.pos.equals(pos)
                ? scope.sample : null;
    }
}
