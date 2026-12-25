package com.axalotl.fabrolia.common.regions;

import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.TickingBlockEntity;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;
import java.util.function.LongPredicate;

/**
 * Island-owned block-entity ticks with a Main-side residual pass.
 * Autonomous units run their own cells serially under their claim; Main partitions remaining cells
 * per island onto region workers under a fail-stop gate while ticking isolated cells and pumping
 * the chunk-system executor. Block entities never change chunk, so {@code RegionizedServer.beCells}
 * maintains a per-cell index with registration sequences merged back into vanilla registration order.
 * {@code Level.blockEntityTickers} remains authoritative for mod compat and cold rebuilds.
 */
public final class IslandBlockEntityTicks {

    private IslandBlockEntityTicks() {}

    /**
     * Vanilla's {@code shouldTickBlocksAt} gate pinned to one simulation snapshot for the whole pass.
     * Workers overlap Main's chunk-system task pump, so live per-BE reads could flip mid-pass and
     * split a contraption across chunks; one snapshot restores vanilla's whole-phase coherence.
     */
    public static final class ChunkTickGate {
        private final LongPredicate blockTicking;
        /** Level supplying pass time on first use when none was provided. */
        private final ServerLevel timeLevel;
        /** Pass game time for Lithium's wrapper tick time ({@link LithiumBlockEntityTickTime}). */
        private long passTime;

        private ChunkTickGate(LongPredicate blockTicking, ServerLevel timeLevel, long passTime) {
            this.blockTicking = blockTicking;
            this.timeLevel = timeLevel;
            this.passTime = passTime;
        }

        /** Gate without a pass time: no Lithium tick time is written (tests). */
        static ChunkTickGate forLevel(ServerLevel level) {
            return new ChunkTickGate(((BlockTickingPassAccess) level).fabrolia$blockTickingPass(), null,
                    LithiumBlockEntityTickTime.NONE);
        }

        /** Gate whose pass time is {@code level.getGameTime()} on the pass's own thread, read lazily. */
        static ChunkTickGate forLevelOwnClock(ServerLevel level) {
            return new ChunkTickGate(((BlockTickingPassAccess) level).fabrolia$blockTickingPass(), level,
                    LithiumBlockEntityTickTime.NONE);
        }

        /** Tests: gate with fixed predicate and pass time, without a level. */
        static ChunkTickGate forTest(LongPredicate blockTicking, long passTime) {
            return new ChunkTickGate(blockTicking, null, passTime);
        }

        long passTime() {
            long t = passTime;
            if (t == LithiumBlockEntityTickTime.NONE && timeLevel != null) {
                passTime = t = timeLevel.getGameTime();
            }
            return t;
        }

        boolean ticks(long chunkKey) {
            return blockTicking.test(chunkKey);
        }
    }

    private static Object registryLock(Level level) {
        return ((BlockEntityTickerAccess) level).fabrolia$blockEntityTickerLock();
    }

    /** Registration and its derived-index receipt share one lock transaction. */
    public static void registerTicker(Level level, TickingBlockEntity ticker, Runnable registration) {
        synchronized (registryLock(level)) {
            registration.run();
            RegionScheduler.onBlockEntityTickerAdded(level, ticker);
        }
    }

    public static void setTickingBlockEntities(Level level, boolean ticking) {
        synchronized (registryLock(level)) {
            level.tickingBlockEntities = ticking;
        }
    }

    /** Also used by vanilla's addAll/clear replacement; no ticker body runs here. */
    public static boolean flushPendingTickers(Level level) {
        synchronized (registryLock(level)) {
            if (level.pendingBlockEntityTickers.isEmpty()) return false;
            level.blockEntityTickers.addAll(level.pendingBlockEntityTickers);
            level.pendingBlockEntityTickers.clear();
            return true;
        }
    }

    /**
     * Main-thread cleanup after vanilla fallback: release the unused derived cell index.
     * While frozen async, an in-flight unit may still read {@code beCells}, so only drain/discard pending adds.
     */
    public static void maintainIndexOnly(Level level) {
        if (!(level instanceof ServerLevel sl)) return;
        RegionizedServer rs = RegionScheduler.forLevel(sl);
        if (rs == null) return;
        boolean frozenAsync = rs.asyncActive && RegionScheduler.isActive()
                && !level.tickRateManager().runsNormally();
        synchronized (registryLock(level)) {
            if (frozenAsync) {
                if (rs.beCellsValid) {
                    rs.drainPendingBeAdds();
                } else {
                    rs.discardPendingBeAdds();
                }
                return;
            }
            rs.releaseBeIndexForVanillaFallback();
        }
    }

    static final LongAdder PUBLISH_FOLDS = new LongAdder();

    /**
     * Main, at tick publish before any island starts tick T ({@link MainClock#publish}): fold pending
     * Main-registered tickers into {@code beCells} so islands starting T before Main's entity phase
     * tick them in T, matching vanilla. Safe to overlap running units (readers hold immutable lists).
     */
    static void foldAtPublish(MinecraftServer server) {
        for (ServerLevel level : server.getAllLevels()) {
            RegionizedServer rs = RegionScheduler.forLevel(level);
            if (rs == null || !rs.asyncActive) continue;
            RegionScheduler.runSuccessBodyIfHealthy(() -> {
                synchronized (registryLock(level)) {
                    int pending = rs.pendingBeAddCount();
                    if (pending == 0 && level.pendingBlockEntityTickers.isEmpty() && rs.beCellsValid) return;
                    preUnitMaintenance(level, rs);
                    PUBLISH_FOLDS.add(pending);
                }
            });
        }
    }

    /** Fold pending tickers and update {@code beCells} under the registry lock (overlaps running units). */
    public static void preUnitMaintenance(ServerLevel level, RegionizedServer rs) {
        synchronized (registryLock(level)) {
            flushPendingTickers(level);
            if (!rs.beCellsValid) {
                rs.rebuildBeCells(level.blockEntityTickers);
            } else {
                rs.drainPendingBeAdds();
            }
        }
    }

    /**
     * One island's BE phase (single-threaded on its unit coordinator). Merges owned + halo cells in
     * registration order, then ticks mid-unit/carried fresh BEs once at the tail; removed wrappers
     * go to {@code rs.unitRemovedBes} for Main's sweep.
     */
    public static void tickIslandCells(ServerLevel level, RegionizedServer rs,
                                       IslandRegistry.PIsland island) {
        // NeoForge loads fresh block entities at the head of the BE phase even when frozen.
        FreshBlockEntities.drainIsland(rs, island);
        if (!level.tickRateManager().runsNormally()) {
            return;
        }
        // Include halo cells so BEs there do not stall; per-chunk gate skips non-ticking chunks.
        long[] owned = island.cells.toLongArray();
        long[] halo = island.haloCells.toLongArray();
        long[] keys = new long[owned.length + halo.length];
        System.arraycopy(owned, 0, keys, 0, owned.length);
        System.arraycopy(halo, 0, keys, owned.length, halo.length);
        Arrays.sort(keys);
        final ChunkTickGate tickable = ChunkTickGate.forLevelOwnClock(level);
        // Fresh BEs are dual-written to pendingUnitBes and Main's pendingBeAdds; Main may fold
        // them into beCells mid-unit. Drain fresh into carryBes, skip carried wrappers during the
        // cell pass (recording seen), and tick them once at the tail until a cell pass observes them
        // (keeps fast-paced islands ticking fresh BEs every unit even before Main folds).
        ArrayList<TickingBlockEntity> fresh = island.drainPendingUnitBes();
        ArrayList<TickingBlockEntity> pendingTail = island.carryBes;
        if (fresh != null) {
            pendingTail.addAll(fresh);
        }
        Set<TickingBlockEntity> pendingSet = null;
        Set<TickingBlockEntity> seen = null;
        if (!pendingTail.isEmpty()) {
            pendingSet = Collections.newSetFromMap(new IdentityHashMap<>());
            pendingSet.addAll(pendingTail);
            seen = Collections.newSetFromMap(new IdentityHashMap<>());
        }
        ArrayList<BlockEntityTickerList> unitLists = new ArrayList<>(keys.length);
        var cells = rs.beCells;
        for (long key : keys) {
            BlockEntityTickerList cell = cells.get(key);
            if (cell != null && !cell.isEmpty()) {
                unitLists.add(cell);
            }
        }
        tickMerged(rs, unitLists, rs.unitRemovedBes, tickable, pendingSet, seen);
        if (!pendingTail.isEmpty()) {
            // Drop carried wrappers whose chunk was reassigned to another island on rebuild.
            pendingTail.removeIf(t -> {
                if (t.isRemoved()) return true;
                BlockPos tp = t.getPos();
                if (tp == null) return false; // posless stub: keep
                return rs.islandOwnerOfChunk(ChunkPos.pack(tp)) != island;
            });
            if (!pendingTail.isEmpty()) {
                tickSlice(pendingTail, rs.unitRemovedBes, tickable, null, null);
            }
            final Set<TickingBlockEntity> seenF = seen;
            pendingTail.removeIf(t -> t.isRemoved() || (seenF != null && seenF.contains(t)));
        }
    }

    /** Returns true if handled here, false to fall back to vanilla serial {@code tickBlockEntities}. */
    public static boolean tickPartitioned(Level level) {
        if (!RegionScheduler.isActive()) {
            return false;
        }
        if (!(level instanceof ServerLevel sl)) return false;
        RegionizedServer rs = RegionScheduler.forLevel(sl);
        if (rs == null) return false;
        // When asyncActive, never fall back to vanilla (islands already ticked their cells); frozen skips both.
        if (!rs.asyncActive) {
            if (rs.islands().size() < 2) return false;
        } else if (IslandCommands.hasRoutedPending()) {
            // No claim held here, so routed batch may grant a lease and unblock parked units early.
            IslandCommands.drainRoutedBatch(true);
        }
        if (!level.tickRateManager().runsNormally()) return false;

        setTickingBlockEntities(level, true);
        try {
            preUnitMaintenance(sl, rs);

            int islandCount = rs.islands().size();
            @SuppressWarnings("unchecked")
            ArrayList<BlockEntityTickerList>[] perIsland = new ArrayList[islandCount];
            int[] perIslandSize = new int[islandCount];
            ArrayList<BlockEntityTickerList> isolatedCells = null;
            final ConcurrentLinkedQueue<TickingBlockEntity> removed = new ConcurrentLinkedQueue<>();
            BlockEntityTickerList posless = null;
            var cells = rs.beCells;
            long[] cellKeys = cells.keySet().toLongArray();
            Arrays.sort(cellKeys);
            for (long cellKey : cellKeys) {
                BlockEntityTickerList cell = cells.get(cellKey);
                if (cell == null || cell.isEmpty()) continue;
                if (cellKey == Long.MIN_VALUE) {
                    posless = cell;
                    continue;
                }
                if (rs.asyncActive) {
                    // Complement of tickIslandCells: skip island-owned + halo cells, keep global/posless.
                    Region cellRegion = rs.regionizer().peekByGridKey(cellKey);
                    if (cellRegion != null && cellRegion.domain != null
                            && cellRegion.domain != rs.globalDomain) {
                        continue;
                    }
                }
                int island = rs.islandForCell(cellKey);
                if (island >= 0 && island < islandCount) {
                    ArrayList<BlockEntityTickerList> lists = perIsland[island];
                    if (lists == null) {
                        perIsland[island] = lists = new ArrayList<>(4);
                    }
                    lists.add(cell);
                    perIslandSize[island] += cell.size();
                } else {
                    if (isolatedCells == null) {
                        isolatedCells = new ArrayList<>(4);
                    }
                    isolatedCells.add(cell);
                }
            }
            ArrayList<Slice> slices = new ArrayList<>(islandCount);
            for (int i = 0; i < islandCount; i++) {
                if (perIsland[i] != null) {
                    slices.add(new Slice(perIsland[i], perIslandSize[i]));
                }
            }
            if (slices.isEmpty()) {
                if (isolatedCells != null) {
                    tickCells(sl, rs, isolatedCells, removed);
                }
                if (posless != null) {
                    tickSlice(posless, removed, ChunkTickGate.forLevelOwnClock(sl));
                }
                sweepRemoved(level, rs, removed);
                return true;
            }
            slices.sort((a, b) -> Integer.compare(b.size(), a.size()));
            final int SMALL_SLICE_THRESHOLD = 3;
            if (slices.size() > 2) {
                ArrayList<BlockEntityTickerList> tinyMerged = null;
                int writeIdx = 0;
                for (int readIdx = 0; readIdx < slices.size(); readIdx++) {
                    Slice s = slices.get(readIdx);
                    if (s.size() < SMALL_SLICE_THRESHOLD && readIdx > 0) {
                        if (tinyMerged == null) {
                            tinyMerged = new ArrayList<>();
                        }
                        tinyMerged.addAll(s.cells());
                    } else {
                        slices.set(writeIdx++, s);
                    }
                }
                while (slices.size() > writeIdx) {
                    slices.remove(slices.size() - 1);
                }
                if (tinyMerged != null && !tinyMerged.isEmpty()) {
                    if (isolatedCells == null) {
                        isolatedCells = tinyMerged;
                    } else {
                        isolatedCells.addAll(tinyMerged);
                    }
                }
            }

            RegionScheduler.drainMainSafeNow();
            final ArrayList<BlockEntityTickerList> isolatedFinal = isolatedCells;
            final FailStopGate gate = new FailStopGate(slices.size());
            Runnable runner = () -> {
                int idx;
                while ((idx = gate.claimSlice()) >= 0) {
                    try {
                        tickCells(sl, rs, slices.get(idx).cells(), removed);
                        RegionScheduler.throwWorkerFailureIfAny();
                    } catch (Throwable th) {
                        Throwable winner = gate.failAndSelect(th);
                        FailStops.rethrow(winner);
                    } finally {
                        gate.finish();
                    }
                }
            };
            int workerRunners = Math.min(slices.size(), Math.max(1, RegionScheduler.workerCount()));
            for (int i = 0; i < workerRunners && !gate.failed(); i++) {
                try {
                    RegionScheduler.enqueueOwnedGroup(runner);
                } catch (Throwable submissionFailure) {
                    gate.failAndSelect(submissionFailure);
                    break;
                }
            }
            if (workerRunners > 0 && !gate.failed()) {
                try {
                    RegionScheduler.wakeWorkers();
                } catch (Throwable wakeFailure) {
                    gate.failAndSelect(wakeFailure);
                }
            }
            if (isolatedFinal != null && gate.claimMainLane()) {
                try {
                    tickCells(sl, rs, isolatedFinal, removed);
                    RegionScheduler.throwWorkerFailureIfAny();
                } catch (Throwable th) {
                    gate.failAndSelect(th);
                } finally {
                    gate.finish();
                }
            }
            runner.run();
            while (gate.hasActive()) {
                if (gate.failed()) {
                    LockSupport.parkNanos(20_000L);
                    continue;
                }
                boolean drained;
                try {
                    drained = RegionScheduler.callSuccessBooleanIfHealthy(
                            () -> sl.getChunkSource().mainThreadProcessor.pollTask());
                } catch (Throwable taskFailure) {
                    gate.failAndSelect(taskFailure);
                    drained = false;
                }
                if (!drained) {
                    LockSupport.parkNanos(20_000L);
                }
            }
            Throwable failure = gate.failure();
            if (failure != null) {
                FailStops.rethrow(failure);
            }
            if (posless != null) {
                tickSlice(posless, removed, ChunkTickGate.forLevelOwnClock(sl));
            }
            sweepRemoved(level, rs, removed);
            return true;
        } finally {
            setTickingBlockEntities(level, false);
        }
    }

    /** K-way merge cells in registration sequence order under one pinned chunk-tick gate. */
    private static void tickCells(ServerLevel level, RegionizedServer rs,
                                  ArrayList<BlockEntityTickerList> cells,
                                  Queue<TickingBlockEntity> removed) {
        tickMerged(rs, cells, removed, ChunkTickGate.forLevelOwnClock(level), null, null);
    }

    static void tickMerged(RegionizedServer rs,
                           List<? extends List<TickingBlockEntity>> lists,
                           Queue<TickingBlockEntity> removed,
                           ChunkTickGate tickable,
                           Set<TickingBlockEntity> skip,
                           Set<TickingBlockEntity> seen) {
        int live = 0;
        List<TickingBlockEntity> only = null;
        for (int i = 0, n = lists.size(); i < n; i++) {
            List<TickingBlockEntity> l = lists.get(i);
            if (l != null && !l.isEmpty()) {
                live++;
                only = l;
            }
        }
        if (live == 0) return;
        if (live == 1) {
            tickSlice(only, removed, tickable, skip, seen);
            return;
        }
        BlockEntityTickerList.Merge merge = new BlockEntityTickerList.Merge(lists, rs.beSeqOf);
        while (merge.advance()) {
            tickOne(merge.ticker(), removed, tickable, skip, seen);
        }
    }

    private static void tickSlice(List<TickingBlockEntity> slice,
                                  Queue<TickingBlockEntity> removed,
                                  ChunkTickGate tickable) {
        tickSlice(slice, removed, tickable, null, null);
    }

    private static void tickSlice(List<TickingBlockEntity> slice,
                                  Queue<TickingBlockEntity> removed,
                                  ChunkTickGate tickable,
                                  Set<TickingBlockEntity> skip,
                                  Set<TickingBlockEntity> seen) {
        for (int i = 0, m = slice.size(); i < m; i++) {
            tickOne(slice.get(i), removed, tickable, skip, seen);
        }
    }

    private static void tickOne(TickingBlockEntity t,
                                Queue<TickingBlockEntity> removed,
                                ChunkTickGate tickable,
                                Set<TickingBlockEntity> skip,
                                Set<TickingBlockEntity> seen) {
        if (skip != null && skip.contains(t)) {
            if (seen != null) seen.add(t); // fold delivered it: carry retires it
            return;
        }
        if (t.isRemoved()) { removed.add(t); return; }
        BlockPos pos = t.getPos();
        if (pos == null) return; // positionless ticker: not admitted, not removed
        if (tickable.ticks(ChunkPos.pack(pos))) {
            RegionScheduler.runSuccessBodyIfHealthy(() -> {
                // Mirror Lithium's Level.tickBlockEntities hook, including sleeping wrappers.
                LithiumBlockEntityTickTime.stamp(t, tickable);
                t.tick();
            });
        }
    }

    /**
     * Main, post-barrier: amortized sweep (<256 wrappers / <=64 ticks) pruning dead tickers from
     * vanilla's list (preserving order) and copy-on-write per-cell lists via registration-time cell
     * (removed wrappers report ZERO pos).
     */
    private static void sweepRemoved(Level level, RegionizedServer rs,
                                     Queue<TickingBlockEntity> removed) {
        HashSet<TickingBlockEntity> pending = rs.pendingBeSweep;
        TickingBlockEntity t;
        while ((t = removed.poll()) != null) {
            pending.add(t);
        }
        while ((t = rs.unitRemovedBes.poll()) != null) {
            pending.add(t);
        }
        if (pending.isEmpty()) return;
        if (pending.size() < 256 && (level.getGameTime() & 63) != 0) return;
        synchronized (registryLock(level)) {
        level.blockEntityTickers.removeIf(pending::contains);
        LongOpenHashSet touched = new LongOpenHashSet(Math.min(64, pending.size()));
        for (TickingBlockEntity dead : pending) {
            rs.beSeqOf.remove(dead);
            long cell = rs.beCellOf.removeLong(dead);
            if (cell != Long.MAX_VALUE) {
                touched.add(cell);
            }
        }
        for (LongIterator it = touched.iterator(); it.hasNext(); ) {
            long cell = it.nextLong();
            BlockEntityTickerList list = rs.beCells.get(cell);
            if (list != null) {
                // Copy-on-write: running units keep their old list and skip dead wrappers via isRemoved.
                BlockEntityTickerList next = list.without(pending);
                if (next.isEmpty()) {
                    rs.beCells.remove(cell);
                } else {
                    rs.beCells.put(cell, next);
                }
            }
        }
        }
        pending.clear();
    }

    /** Fail-stop fan-out gate: workers claim slice ordinals until one fails;
     *  the first failure wins and every later claim returns -1. */
    static final class FailStopGate {
        private final int sliceCount;
        private int nextSlice;
        private int active;
        private Throwable failure;

        FailStopGate(int sliceCount) {
            this.sliceCount = sliceCount;
        }

        synchronized int claimSlice() {
            if (failure != null || nextSlice >= sliceCount) return -1;
            active++;
            return nextSlice++;
        }

        synchronized boolean claimMainLane() {
            if (failure != null) return false;
            active++;
            return true;
        }

        synchronized boolean fail(Throwable thrown) {
            if (failure != null) return false;
            failure = thrown;
            notifyAll();
            return true;
        }

        Throwable failAndSelect(Throwable candidate) {
            fail(candidate);
            Throwable winner = RegionScheduler.publishFatalAndSelectWinner(candidate);
            synchronized (this) {
                failure = winner;
                notifyAll();
                return winner;
            }
        }

        synchronized void finish() {
            active--;
            notifyAll();
        }

        synchronized boolean hasActive() {
            return active != 0;
        }

        synchronized boolean failed() {
            return failure != null;
        }

        synchronized Throwable failure() {
            return failure;
        }
    }

    private record Slice(ArrayList<BlockEntityTickerList> cells, int size) {
    }
}
