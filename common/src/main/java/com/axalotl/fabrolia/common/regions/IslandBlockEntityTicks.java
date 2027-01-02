package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.regions.BlockEntityTickerList.Admission;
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
import java.util.List;
import java.util.Map;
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
        final boolean preselectChunks;

        private ChunkTickGate(LongPredicate blockTicking, ServerLevel timeLevel, long passTime,
                              boolean preselectChunks) {
            this.blockTicking = blockTicking;
            this.timeLevel = timeLevel;
            this.passTime = passTime;
            this.preselectChunks = preselectChunks;
        }

        /** Gate without a pass time: no Lithium tick time is written (tests). */
        static ChunkTickGate forLevel(ServerLevel level) {
            return new ChunkTickGate(((BlockTickingPassAccess) level).fabrolia$blockTickingPass(), null,
                    LithiumBlockEntityTickTime.NONE, true);
        }

        /** Gate whose pass time is {@code level.getGameTime()} on the pass's own thread, read lazily. */
        static ChunkTickGate forLevelOwnClock(ServerLevel level, boolean preselectChunks) {
            return new ChunkTickGate(((BlockTickingPassAccess) level).fabrolia$blockTickingPass(), level,
                    LithiumBlockEntityTickTime.NONE, preselectChunks);
        }

        ChunkTickGate fork() {
            return new ChunkTickGate(blockTicking, timeLevel, timeLevel == null ? passTime
                    : LithiumBlockEntityTickTime.NONE, preselectChunks);
        }

        /** Tests: gate with fixed predicate and pass time, without a level. */
        static ChunkTickGate forTest(LongPredicate blockTicking, long passTime) {
            return new ChunkTickGate(blockTicking, null, passTime, true);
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

    /** Dead or possibly dead wrappers bypass the chunk admission gate on their owner's next pass. */
    public static void notePotentialRemoval(Level level, long chunk) {
        if (!(level instanceof ServerLevel sl)) return;
        RegionizedServer rs = RegionScheduler.forLevel(sl);
        if (rs == null) return;
        rs.dirtyBeChunks.put(chunk, Boolean.TRUE);
        if (LithiumBlockEntityTickTime.sleepingTickerSkipAvailable()) {
            var cell = rs.beCells.get(rs.regionizer().grid.keyFor(chunk));
            var list = cell == null ? null : cell.chunk(chunk);
            if (list != null && list.sleep != null) list.sleep.signal(Long.MIN_VALUE);
        }
    }

    /** A rebinding that cannot prove the registered chunk keeps the live-position pass. */
    public static void useLiveTickerPositions(Level level) {
        if (!(level instanceof ServerLevel sl)) return;
        RegionizedServer rs = RegionScheduler.forLevel(sl);
        if (rs != null) rs.beChunkSkipping = false;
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
            rs.pruneAbsentDirtyBeChunks();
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
        final ChunkTickGate tickable = ChunkTickGate.forLevelOwnClock(level, rs.beChunkSkipping);
        // Main may already have folded a fresh registration. Visit indexed wrappers in their original
        // order with all the other cells, and run only registrations missing from this pass at the tail.
        island.foldPendingUnitBes();
        var pendingTail = island.carryBes;
        ArrayList<BlockEntityTickerList> unitLists = new ArrayList<>(keys.length);
        if (pendingTail.isEmpty()) {
            collectUnitLists(rs, keys, unitLists);
        } else {
            // Fold and list capture share one cut, including chunks excluded from this tick's merge.
            synchronized (registryLock(level)) {
                pendingTail.removeIf(p -> rs.beRegistrationFolded(p));
                collectUnitLists(rs, keys, unitLists);
            }
        }
        tickMerged(rs, unitLists, rs.unitRemovedBes, tickable);
        if (!pendingTail.isEmpty()) {
            pendingTail.removeIf(p -> rs.islandOwnerOfCell(p.cellKey()) != island
                    || queueRemoval(p.ticker(), rs.unitRemovedBes));
            for (var receipt : pendingTail) tickOne(receipt.ticker(), rs.unitRemovedBes, tickable, false);
            pendingTail.removeIf(p -> queueRemoval(p.ticker(), rs.unitRemovedBes));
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
            final ChunkTickGate tickable = ChunkTickGate.forLevelOwnClock(sl, rs.beChunkSkipping);

            int islandCount = rs.asyncActive ? 0 : rs.islands().size();
            @SuppressWarnings("unchecked")
            ArrayList<BlockEntityTickerList>[] perIsland = new ArrayList[islandCount];
            int[] perIslandSize = new int[islandCount];
            ArrayList<BlockEntityTickerList> isolatedCells = null;
            final ConcurrentLinkedQueue<TickingBlockEntity> removed = new ConcurrentLinkedQueue<>();
            BlockEntityTickerCell posless = null;
            var cells = rs.beCells;
            long[] cellKeys = cells.keySet().toLongArray();
            Arrays.sort(cellKeys);
            for (long cellKey : cellKeys) {
                BlockEntityTickerCell cell = cells.get(cellKey);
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
                int island = islandCount == 0 ? -1 : rs.islandForCell(cellKey);
                if (island >= 0 && island < islandCount) {
                    ArrayList<BlockEntityTickerList> lists = perIsland[island];
                    if (lists == null) {
                        perIsland[island] = lists = new ArrayList<>(4);
                    }
                    cell.collect(lists);
                    perIslandSize[island] += cell.size();
                } else {
                    if (isolatedCells == null) {
                        isolatedCells = new ArrayList<>(4);
                    }
                    cell.collect(isolatedCells);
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
                    tickMerged(rs, isolatedCells, removed, tickable);
                }
                tickPositionless(posless, removed, tickable);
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
                        tickMerged(rs, slices.get(idx).cells(), removed, tickable.fork());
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
                    tickMerged(rs, isolatedFinal, removed, tickable.fork());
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
            tickPositionless(posless, removed, tickable);
            sweepRemoved(level, rs, removed);
            return true;
        } finally {
            setTickingBlockEntities(level, false);
        }
    }

    static void collectUnitLists(RegionizedServer rs, long[] keys, List<BlockEntityTickerList> lists) {
        var cells = rs.beCells;
        for (long key : keys) {
            BlockEntityTickerCell cell = cells.get(key);
            if (cell != null) cell.collect(lists);
        }
    }

    private static void tickPositionless(BlockEntityTickerCell positionless,
                                         Queue<TickingBlockEntity> removed, ChunkTickGate tickable) {
        if (positionless == null) return;
        tickSlice(null, positionless.positionless(), removed, tickable.fork());
    }

    /** K-way merge admitted chunk lists in registration sequence order. */
    static void tickMerged(RegionizedServer rs,
                           List<? extends List<TickingBlockEntity>> lists,
                           Queue<TickingBlockEntity> removed,
                           ChunkTickGate tickable) {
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
        boolean preselect = canPreselect(rs, tickable);
        boolean deferSleep = preselect && rs.asyncActive && rs.beSleepSkipping
                && LithiumBlockEntityTickTime.sleepingTickerSkipAvailable();
        if (live == 1 && !deferSleep) {
            tickSlice(rs, only, removed, tickable);
            return;
        }
        BlockEntityTickerList.Merge merge = preselect
                ? new BlockEntityTickerList.Merge(lists, Map.of(), l -> admit(rs, l, tickable), Long.MIN_VALUE,
                        deferSleep ? tickable.passTime() : LithiumBlockEntityTickTime.NONE)
                : new BlockEntityTickerList.Merge(lists, Map.of());
        long last = Long.MIN_VALUE;
        boolean completed = false;
        try {
            for (;;) {
                // An unproven foreign rebind reopens the same registration cut at the current ordinal.
                if (preselect && !rs.beChunkSkipping) {
                    preselect = false;
                    merge.close(lists, false);
                    merge = new BlockEntityTickerList.Merge(lists, Map.of(), l -> Admission.TICK, last);
                }
                if (!merge.advance()) {
                    completed = true;
                    return;
                }
                last = merge.sequence();
                if (merge.removalOnly()) {
                    queueRemoval(merge.ticker(), removed);
                } else {
                    TickingBlockEntity ticker = merge.ticker();
                    tickOne(ticker, removed, tickable, preselect && indexedChunk(merge.list()));
                    merge.noteSleep(ticker);
                }
            }
        } finally {
            merge.close(lists, completed);
        }
    }

    public static String sleepingTickerBlocker(ServerLevel level) {
        RegionizedServer rs = RegionScheduler.forLevel(level);
        if (rs == null) return null;
        if (!rs.beChunkSkipping) return "a ticker in this level needs live position checks";
        if (!rs.beSleepSkipping) return "a ticker in this level has multiple registration orders";
        return null;
    }

    private static boolean canPreselect(RegionizedServer rs, ChunkTickGate gate) {
        return rs != null && gate.preselectChunks && rs.beChunkSkipping;
    }

    private static boolean indexedChunk(List<TickingBlockEntity> list) {
        return list instanceof BlockEntityTickerList indexed && indexed.chunk != BlockEntityTickerChunk.LIVE_POSITION;
    }

    private static Admission admit(RegionizedServer rs, List<TickingBlockEntity> list, ChunkTickGate gate) {
        if (!indexedChunk(list)) return Admission.TICK;
        var indexed = (BlockEntityTickerList) list;
        boolean ticking = gate.ticks(indexed.chunk);
        boolean check = indexed.checkAfterRebuild;
        if (check) indexed.checkAfterRebuild = false;
        if (!rs.dirtyBeChunks.isEmpty()) check |= rs.dirtyBeChunks.remove(indexed.chunk) != null;
        // An earlier ticker may still clear a removal. Inspect the wrapper at its normal visit.
        if (ticking) return check ? Admission.FULL_TICK : Admission.TICK;
        return check ? Admission.REMOVAL_ONLY : Admission.SKIP;
    }

    private static void tickSlice(RegionizedServer rs, List<TickingBlockEntity> slice,
                                  Queue<TickingBlockEntity> removed,
                                  ChunkTickGate tickable) {
        boolean admitted = canPreselect(rs, tickable) && indexedChunk(slice);
        if (admitted) {
            Admission admission = admit(rs, slice, tickable);
            if (admission == Admission.SKIP) return;
            if (admission == Admission.REMOVAL_ONLY) {
                for (int i = 0, m = slice.size(); i < m; i++) queueRemoval(slice.get(i), removed);
                return;
            }
        }
        for (int i = 0, m = slice.size(); i < m; i++) {
            tickOne(slice.get(i), removed, tickable, admitted && rs.beChunkSkipping);
        }
    }

    private static boolean queueRemoval(TickingBlockEntity ticker, Queue<TickingBlockEntity> removed) {
        if (!ticker.isRemoved()) return false;
        LithiumBlockEntityTickTime.removed(ticker);
        removed.add(ticker);
        return true;
    }

    private static void tickOne(TickingBlockEntity t,
                                Queue<TickingBlockEntity> removed,
                                ChunkTickGate tickable,
                                boolean admitted) {
        if (queueRemoval(t, removed)) return;
        BlockPos pos = t.getPos();
        if (pos == null) return; // positionless ticker: not admitted, not removed
        if (admitted || tickable.ticks(ChunkPos.pack(pos))) {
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
        Set<TickingBlockEntity> pending = rs.pendingBeSweep;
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
        level.pendingBlockEntityTickers.removeIf(pending::contains);
        rs.discardRemovedBeAdds(pending);
        LongOpenHashSet touched = new LongOpenHashSet(Math.min(64, pending.size()));
        for (TickingBlockEntity dead : pending) {
            rs.forgetBeSequences(dead);
            long cell = rs.beCellOf.removeLong(dead);
            if (cell != Long.MAX_VALUE) {
                touched.add(cell);
            }
        }
        for (LongIterator it = touched.iterator(); it.hasNext(); ) {
            long cell = it.nextLong();
            BlockEntityTickerCell list = rs.beCells.get(cell);
            if (list != null) {
                // Copy-on-write: running units keep their old list and skip dead wrappers via isRemoved.
                BlockEntityTickerCell next = list.without(pending);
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
