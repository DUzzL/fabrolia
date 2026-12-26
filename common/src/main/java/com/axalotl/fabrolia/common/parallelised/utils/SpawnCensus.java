package com.axalotl.fabrolia.common.parallelised.utils;

import com.axalotl.fabrolia.api.fastutil.Long2IntConcurrentHashMap;
import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.mixin.world.ServerLevelEntityManagerAccessor;
import com.axalotl.fabrolia.common.regions.FailStops;
import com.axalotl.fabrolia.common.regions.RegionGrid;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrays;
import it.unimi.dsi.fastutil.longs.LongList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.biome.MobSpawnSettings;
import net.minecraft.world.level.chunk.LevelChunk;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinTask;
import java.util.concurrent.RecursiveAction;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Incremental regional spawn census: per-chunk, per-category counts maintained via per-entity
 * {@link Ledger} entries (live + corpse buckets) so {@code NaturalSpawner.createState} reduces
 * O(occupied chunks × categories) while evaluating chunk spawnability and entity-ticking corpse
 * rules live. Periodic 256-gt audits reconcile through {@link #update} to preserve the ledger invariant.
 */
public final class SpawnCensus {

    private SpawnCensus() {}

    /** Present only on levels with the Fabric per-player cap integration. */
    public interface AreaCapsSource {
        AreaCaps<ServerPlayer, Entity> fabrolia$areaCaps();
    }

    private static final MobCategory[] CATEGORIES = MobCategory.values();
    private static final int C = CATEGORIES.length;
    static final RegionGrid CELL_GRID = new RegionGrid(CellIndex.SHIFT);
    static final int REDUCE_GRAIN = 512;

    /** Mixin duck on {@link Entity}: the last-applied census contribution. */
    public interface Ledger {
        Object fabrolia$censusLock();
        ServerLevel fabrolia$censusLevel();
        void fabrolia$setCensusLevel(ServerLevel level);
        long fabrolia$censusChunk();
        void fabrolia$setCensusChunk(long chunkKey);
        /** 0 = none; else bits0-1 bucket (1 live, 2 corpse), bit2 mob-flag, bits3+ category ordinal. */
        int fabrolia$censusState();
        void fabrolia$setCensusState(int state);
    }

    static final class LevelCensus {
        /** Reversibly mixed packed chunk key -> [category counts, Mob-only counts]. */
        final ConcurrentHashMap<Long, AtomicIntegerArray> live = new ConcurrentHashMap<>();
        final ConcurrentHashMap<Long, AtomicIntegerArray> corpse = new ConcurrentHashMap<>();
        final CellIndex liveCells = new CellIndex();
        final CellIndex corpseCells = new CellIndex();
        final VectorUpdate[] liveUpdates = fabrolia$vectorUpdates(liveCells);
        final VectorUpdate[] corpseUpdates = fabrolia$vectorUpdates(corpseCells);
        final Set<Entity> costBearing = ConcurrentHashMap.newKeySet();
        volatile Predicate<EntityType<?>> costTypes;
        volatile long costTypesBuiltAt = Long.MIN_VALUE;
    }

    // Spread packed X^Z hashes so chunks along x == z do not collide into one CHM bin.
    static long fabrolia$mapKey(long packedPosition) {
        return HashCommon.mix(packedPosition);
    }

    static long fabrolia$position(long mapKey) {
        return HashCommon.invMix(mapKey);
    }

    /** Occupancy word per region cell of one ledger map; updated inside the ledger key remap. */
    static final class CellIndex {
        private static final int SHIFT = RegionGrid.DEFAULT_SHIFT;
        private static final int LOCAL_MASK = (1 << SHIFT) - 1;
        private final ConcurrentHashMap<Long, Cell> byCell = new ConcurrentHashMap<>();

        private static final class Cell {
            volatile long occupied;

            Cell(long occupied) {
                this.occupied = occupied;
            }
        }

        private static long bit(long chunkKey) {
            int x = ChunkPos.getX(chunkKey) & LOCAL_MASK;
            int z = ChunkPos.getZ(chunkKey) & LOCAL_MASK;
            return 1L << ((z << SHIFT) | x);
        }
        /** Sweep remapping for the owning ledger map: drop a zero vector and its index key. */
        final BiFunction<Long, AtomicIntegerArray, AtomicIntegerArray> retainNonZero = (key, vector) -> {
            for (int i = 0; i < 2 * C; i++) {
                if (vector.get(i) != 0) return vector;
            }
            remove(fabrolia$position(key));
            return null;
        };

        void add(long chunkKey) {
            long bit = bit(chunkKey);
            byCell.compute(fabrolia$mapKey(CELL_GRID.keyFor(chunkKey)), (ignored, cell) -> {
                if (cell == null) return new Cell(bit);
                cell.occupied |= bit;
                return cell;
            });
        }

        void remove(long chunkKey) {
            long bit = bit(chunkKey);
            byCell.computeIfPresent(fabrolia$mapKey(CELL_GRID.keyFor(chunkKey)), (ignored, cell) -> {
                long remaining = cell.occupied & ~bit;
                // Keep the detached holder sealed: a reader that fetched it
                // can still observe the word from before the deletion. Any
                // later insertion creates a different holder.
                if (remaining == 0) return null;
                cell.occupied = remaining;
                return cell;
            });
        }

        long mask(Long mixedCellKey) {
            Cell cell = byCell.get(mixedCellKey);
            return cell == null ? 0L : cell.occupied;
        }
    }

    private static final ConcurrentHashMap<ServerLevel, LevelCensus> LEVELS = new ConcurrentHashMap<>();

    static LevelCensus census(ServerLevel level) {
        return LEVELS.computeIfAbsent(level, k -> new LevelCensus());
    }

    public static void clearLevel(ServerLevel level) {
        LEVELS.remove(level);
    }

    // ---- events --------------------------------------------------------

    /** Single funnel: subtract the recorded contribution, re-evaluate, add the
     *  new one. {@code tracked} is the SpawnIndex visibility fact (null = refresh
     *  only if still tracked here). Index admission retires any previous level's
     *  entry before passing true. */
    public static void update(ServerLevel level, Entity e, Boolean tracked) {
        if (!(e instanceof Ledger led) || level == null) {
            return;
        }
        synchronized (led.fabrolia$censusLock()) {
            boolean t = tracked == null || tracked;
            if (tracked != null && tracked) {
                led.fabrolia$setCensusLevel(level);
            } else if (led.fabrolia$censusLevel() != level) {
                // Late refreshes and departures from an old level do not own
                // the destination's ledger, even when the entity is reused.
                return;
            } else if (!t) {
                led.fabrolia$setCensusLevel(null);
            }
            int oldState = led.fabrolia$censusState();
            long oldChunk = led.fabrolia$censusChunk();
            int newState = 0;
            long newChunk = 0L;
            if (t && !e.isRemoved()) {
                MobCategory cat = e.getType().getCategory();
                boolean persistentSkip = e instanceof Mob m
                        && (m.isPersistenceRequired() || m.requiresCustomPersistence());
                if (cat != MobCategory.MISC && !persistentSkip) {
                    boolean corpse = e instanceof LivingEntity le && le.isDeadOrDying();
                    newChunk = ChunkPos.pack(e.blockPosition());
                    newState = (corpse ? 2 : 1)
                            | (e instanceof Mob ? 4 : 0)
                            | (cat.ordinal() << 3);
                }
            }
            if (oldState == newState && (newState == 0 || oldChunk == newChunk)) {
                fabrolia$syncCostSet(level, e, newState != 0);
                return;
            }
            LevelCensus c = census(level);
            if (oldState != 0) {
                fabrolia$apply(c, oldChunk, oldState, -1);
            }
            if (newState != 0) {
                fabrolia$apply(c, newChunk, newState, +1);
            }
            // Live -> corpse changes the vanilla bucket, not the addon's
            // visible population. No observer runs after the ledger receipt:
            // commit both projections under the entity lock, or fail-stop.
            // Deliberate difference from Per Player Spawns 3.2.2 (within one tick):
            // every tracked entity, passengers and jockeys included, is charged here
            // at once. The stock addon charges only the root until its next-tick recount.
            if (level instanceof AreaCapsSource source
                    && (oldChunk != newChunk || oldState == 0 || newState == 0 || (oldState >>> 3) != (newState >>> 3))) {
                try {
                    source.fabrolia$areaCaps().change(e, oldChunk, oldState == 0 ? -1 : oldState >>> 3,
                            newChunk, newState == 0 ? -1 : newState >>> 3);
                } catch (Throwable failure) {
                    FailStops.<RuntimeException>rethrow(RegionScheduler.publishFatalAndSelectWinner(failure));
                }
            }
            led.fabrolia$setCensusChunk(newChunk);
            led.fabrolia$setCensusState(newState);
            fabrolia$syncCostSet(level, e, newState != 0);
        }
    }

    private static void fabrolia$apply(LevelCensus c, long chunkKey, int state, int sign) {
        boolean corpse = (state & 3) == 2;
        var map = corpse ? c.corpse : c.live;
        var updates = corpse ? c.corpseUpdates : c.liveUpdates;
        map.compute(fabrolia$mapKey(chunkKey), updates[((state >>> 2) << 1) | (sign > 0 ? 1 : 0)]);
    }

    /** Cache the finite update operations instead of capturing state on every event. */
    private static VectorUpdate[] fabrolia$vectorUpdates(CellIndex index) {
        VectorUpdate[] updates = new VectorUpdate[4 * C];
        for (int category = 0; category < C; category++) {
            for (int mob = 0; mob < 2; mob++) {
                int slot = (category << 2) | (mob << 1);
                updates[slot] = new VectorUpdate(index, category, mob != 0, -1);
                updates[slot + 1] = new VectorUpdate(index, category, mob != 0, 1);
            }
        }
        return updates;
    }

    private static final class VectorUpdate
            implements BiFunction<Long, AtomicIntegerArray, AtomicIntegerArray> {
        private final CellIndex index;
        private final int category;
        private final boolean mob;
        private final int sign;

        private VectorUpdate(CellIndex index, int category, boolean mob, int sign) {
            this.index = index;
            this.category = category;
            this.mob = mob;
            this.sign = sign;
        }

        @Override
        public AtomicIntegerArray apply(Long key, AtomicIntegerArray vector) {
            if (vector == null) {
                vector = new AtomicIntegerArray(2 * C);
                index.add(fabrolia$position(key));
            }
            vector.addAndGet(category, sign);
            if (mob) vector.addAndGet(C + category, sign);
            return vector;
        }
    }

    private static void fabrolia$syncCostSet(ServerLevel level, Entity e, boolean contributing) {
        LevelCensus c = census(level);
        if (!fabrolia$costTypes(level, c).test(e.getType())) {
            return;
        }
        if (contributing) {
            c.costBearing.add(e);
        } else {
            c.costBearing.remove(e);
        }
    }

    private static final Predicate<EntityType<?>> ANY_COST_TYPE = type -> true;

    /**
     * Types with a {@code MobSpawnCost} in the level's dimension type or biomes (or any type if timelines supply the
     * attribute).
     */
    private static Predicate<EntityType<?>> fabrolia$costTypes(ServerLevel level, LevelCensus c) {
        var t = c.costTypes;
        long now = level.getGameTime();
        if (t != null && now - c.costTypesBuiltAt < 6000L) {
            return t;
        }
        var attribute = EnvironmentAttributes.NATURAL_MOB_SPAWNS;
        boolean timelineSupplied = false;
        for (var timeline : level.dimensionType().timelines()) {
            if (timeline.value().attributes().contains(attribute)) {
                timelineSupplied = true;
                break;
            }
        }
        Predicate<EntityType<?>> built;
        if (timelineSupplied) {
            built = ANY_COST_TYPE;
        } else {
            Set<EntityType<?>> types = new HashSet<>(
                    level.dimensionType().attributes()
                            .applyModifier(attribute, MobSpawnSettings.EMPTY)
                            .allSpawnCosts().keySet());
            for (var biome : level.registryAccess().lookupOrThrow(Registries.BIOME)) {
                types.addAll(biome.getAttributes()
                        .applyModifier(attribute, MobSpawnSettings.EMPTY)
                        .allSpawnCosts().keySet());
            }
            Set<EntityType<?>> frozen = Set.copyOf(types);
            built = frozen::contains;
        }
        c.costTypes = built;
        c.costTypesBuiltAt = now;
        return built;
    }

    public record Reduced(Object2IntOpenHashMap<MobCategory> counts,
                          Long2ObjectOpenHashMap<int[]> mobSeed,
                          int totalMobs) {}

    /** Result accumulator for one contiguous range [from, to) of the sorted key snapshot. */
    static final class CensusPart {
        final int from;
        final int to;
        final int[] counts = new int[C];
        int[][] mobSeedByOffset;
        int mobSeedSize;
        int totalMobs;

        CensusPart(int from, int to) {
            if (from < 0 || to < from) {
                throw new IllegalArgumentException("invalid census range " + from + ".." + to);
            }
            this.from = from;
            this.to = to;
        }

        void putMobSeed(int sortedKeysIndex, int[] mobs) {
            int offset = sortedKeysIndex - from;
            if (offset < 0 || offset >= to - from || mobs == null) {
                throw new IllegalArgumentException("invalid census seed index " + sortedKeysIndex);
            }
            int[][] byOffset = mobSeedByOffset;
            if (byOffset == null) {
                mobSeedByOffset = byOffset = new int[to - from][];
            }
            if (byOffset[offset] != null) {
                throw new IllegalStateException("duplicate census seed index " + sortedKeysIndex);
            }
            byOffset[offset] = mobs;
            mobSeedSize++;
        }
    }

    static int fabrolia$reduceBatchSize(int keyCount, int parallelism) {
        if (keyCount < 0) {
            throw new IllegalArgumentException("negative key count");
        }
        int workers = Math.max(1, parallelism);
        int fairShare = (int) (((long) keyCount + workers - 1L) / workers);
        return Math.max(REDUCE_GRAIN, fairShare);
    }

    static int fabrolia$reduceBatchCount(int keyCount, int batchSize) {
        if (keyCount < 0 || batchSize <= 0) {
            throw new IllegalArgumentException("invalid census batch shape");
        }
        return (int) (((long) keyCount + batchSize - 1L) / batchSize);
    }

    /** O(occupied chunks × categories) reduce; fans out over the shared pool for large key sets. */
    public static Reduced reduce(ServerLevel level, NaturalSpawner.ChunkGetter chunkGetter) {
        LevelCensus c = census(level);
        return reduce(level, c, chunkGetter, false, fabrolia$snapshotKeys(c));
    }

    /** Serial reduce over {@code cells} for an island coordinator's lane census. */
    public static Reduced reduceSerialCells(ServerLevel level, NaturalSpawner.ChunkGetter chunkGetter,
                                            LongList cells, int cellShift) {
        if (cellShift != CELL_GRID.shift) {
            throw new IllegalStateException("island lane grid shift " + cellShift
                    + " does not match the census cell index shift " + CELL_GRID.shift);
        }
        LevelCensus c = census(level);
        return reduce(level, c, chunkGetter, true, fabrolia$snapshotCellKeys(c, cells));
    }

    private static Reduced reduce(ServerLevel level, LevelCensus c, NaturalSpawner.ChunkGetter chunkGetter,
                                  boolean serial, long[] keys) {
        Long2IntConcurrentHashMap ticking = ((TickingChunksAccess)
                ((ServerLevelEntityManagerAccessor) level).fabrolia$entityManager()).fabrolia$tickingChunks();
        if (keys.length == 0) {
            Reduced[] empty = new Reduced[1];
            RegionScheduler.runSuccessBodyIfHealthy(() -> empty[0] = new Reduced(
                    new Object2IntOpenHashMap<>(C),
                    new Long2ObjectOpenHashMap<>(16), 0));
            return empty[0];
        }

        if (!serial
                && keys.length >= 1024
                && ParallelProcessor.executor instanceof ForkJoinPool fjp
                && ParallelProcessor.getPoolSize() > 1) {
            int batchSize = fabrolia$reduceBatchSize(keys.length, ParallelProcessor.getPoolSize());
            int batchCount = fabrolia$reduceBatchCount(keys.length, batchSize);
            CensusPart[] parts = new CensusPart[batchCount];
            CensusRangeTask[] tasks = new CensusRangeTask[batchCount];
            ParallelSpawnHelper.SpawnFanoutGate gate = new ParallelSpawnHelper.SpawnFanoutGate();
            int b = 0;
            for (int from = 0; from < keys.length; from += batchSize) {
                int to = Math.min(from + batchSize, keys.length);
                CensusPart part = new CensusPart(from, to);
                parts[b] = part;
                tasks[b] = new CensusRangeTask(gate, c, ticking, chunkGetter, keys, part);
                b++;
            }
            int submitted = 0;
            try {
                while (submitted < batchCount) {
                    CensusRangeTask task = tasks[submitted];
                    submitted++;
                    gate.runNext(() -> fjp.execute(task));
                }
            } catch (Throwable submissionFailure) {
                gate.publishFailure(submissionFailure);
            }
            fabrolia$awaitCensusFanIn(tasks, submitted, gate);
            return fabrolia$mergeParts(keys, parts);
        }

        CensusPart part = new CensusPart(0, keys.length);
        fabrolia$reduceRange(c, ticking, chunkGetter, keys, part, null);
        return fabrolia$mergeParts(keys, new CensusPart[] {part});
    }

    static long[] fabrolia$snapshotKeys(LevelCensus census) {
        long[][] snapshot = new long[1][];
        RegionScheduler.runSuccessBodyIfHealthy(
                () -> {
                    LongOpenHashSet union = new LongOpenHashSet();
                    union.addAll(census.live.keySet());
                    union.addAll(census.corpse.keySet());
                    long[] keys = union.toLongArray();
                    for (int i = 0; i < keys.length; i++) keys[i] = fabrolia$position(keys[i]);
                    Arrays.sort(keys);
                    snapshot[0] = keys;
                });
        return snapshot[0];
    }

    static long[] fabrolia$snapshotCellKeys(LevelCensus census, LongList cells) {
        long[][] snapshot = new long[1][];
        RegionScheduler.runSuccessBodyIfHealthy(
                () -> {
                    long[] cellKeys = LongArrays.EMPTY_ARRAY;
                    long[] masks = LongArrays.EMPTY_ARRAY;
                    int observed = 0;
                    long population = 0;
                    for (int i = 0, n = cells.size(); i < n; i++) {
                        long cell = cells.getLong(i);
                        Long mixedCellKey = fabrolia$mapKey(cell);
                        long mask = census.liveCells.mask(mixedCellKey) | census.corpseCells.mask(mixedCellKey);
                        if (mask == 0L) continue;
                        if (observed == cellKeys.length) {
                            cellKeys = LongArrays.grow(cellKeys, observed + 1);
                            masks = Arrays.copyOf(masks, cellKeys.length);
                        }
                        cellKeys[observed] = cell;
                        masks[observed++] = mask;
                        population += Long.bitCount(mask);
                    }
                    if (observed == 0) {
                        snapshot[0] = LongArrays.EMPTY_ARRAY;
                        return;
                    }
                    if (population <= 2L * observed && population <= it.unimi.dsi.fastutil.Arrays.MAX_ARRAY_SIZE) {
                        snapshot[0] = fabrolia$expandSparseCells(cellKeys, masks, observed, (int) population);
                        return;
                    }
                    LongArrays.quickSort(cellKeys, masks, 0, observed);
                    int unique = 0;
                    long keyCount = 0;
                    for (int i = 0; i < observed;) {
                        long cell = cellKeys[i];
                        long mask = masks[i++];
                        while (i < observed && cellKeys[i] == cell) mask |= masks[i++];
                        cellKeys[unique] = cell;
                        masks[unique++] = mask;
                        keyCount += Long.bitCount(mask);
                    }
                    long[] keys = new long[Math.toIntExact(keyCount)];
                    fabrolia$expandCellBands(cellKeys, masks, unique, keys);
                    snapshot[0] = keys;
                });
        return snapshot[0];
    }

    private static long[] fabrolia$expandSparseCells(long[] cellKeys, long[] masks,
                                                     int count, int population) {
        long[] keys = new long[population];
        int offset = 0;
        for (int i = 0; i < count; i++) {
            long cell = cellKeys[i];
            long base = ChunkPos.pack(CELL_GRID.regionX(cell) << CellIndex.SHIFT,
                    CELL_GRID.regionZ(cell) << CellIndex.SHIFT);
            long mask = masks[i];
            do {
                int bit = Long.numberOfTrailingZeros(mask);
                keys[offset++] = base | ((long) (bit >>> CellIndex.SHIFT) << 32)
                        | (bit & CellIndex.LOCAL_MASK);
                mask &= mask - 1L;
            } while (mask != 0L);
        }
        Arrays.sort(keys);
        int unique = 1;
        for (int i = 1; i < keys.length; i++) {
            if (keys[i] == keys[unique - 1]) continue;
            if (unique != i) keys[unique] = keys[i];
            unique++;
        }
        return LongArrays.trim(keys, unique);
    }

    /** Walk rows in packed-long order (signed Z, then unsigned X) so no per-chunk sort is needed. */
    private static void fabrolia$expandCellBands(long[] cellKeys, long[] masks, int count, long[] out) {
        final int side = 1 << CellIndex.SHIFT;
        final long rowMask = (1L << side) - 1L;
        int offset = 0;
        for (int first = 0; first < count;) {
            int cellZ = CELL_GRID.regionZ(cellKeys[first]);
            int end = first + 1;
            long rows = masks[first];
            while (end < count && CELL_GRID.regionZ(cellKeys[end]) == cellZ) {
                rows |= masks[end++];
            }
            do {
                int shift = Long.numberOfTrailingZeros(rows) & -side;
                int z = (cellZ << CellIndex.SHIFT) | (shift >>> CellIndex.SHIFT);
                for (int i = first; i < end; i++) {
                    int row = (int) ((masks[i] >>> shift) & rowMask);
                    if (row == 0) continue;
                    long base = ChunkPos.pack(CELL_GRID.regionX(cellKeys[i]) << CellIndex.SHIFT, z);
                    do {
                        out[offset++] = base | Integer.numberOfTrailingZeros(row);
                        row &= row - 1;
                    } while (row != 0);
                }
                rows &= ~(rowMask << shift);
            } while (rows != 0L);
            first = end;
        }
    }

    static void fabrolia$reduceRange(
            LevelCensus census,
            Long2IntConcurrentHashMap ticking,
            NaturalSpawner.ChunkGetter chunkGetter,
            long[] keys,
            CensusPart out,
            ParallelSpawnHelper.SpawnFanoutGate gate) {
        boolean[] queryAccepted = new boolean[1];
        Consumer<LevelChunk> accepted = chunk -> queryAccepted[0] = true;
        for (int i = out.from; i < out.to; i++) {
            if (gate != null) {
                gate.admitNext();
            }
            long key = keys[i];
            int sortedKeysIndex = i;
            RegionScheduler.runSuccessBodyIfHealthy(() -> {
                queryAccepted[0] = false;
                chunkGetter.query(key, accepted);
                if (!queryAccepted[0]) return;

                Long mixedKey = fabrolia$mapKey(key);
                AtomicIntegerArray live = census.live.get(mixedKey);
                AtomicIntegerArray corpse = ticking.get(key) != 0
                        ? census.corpse.get(mixedKey) : null;
                int[] mobs = null;
                for (int cat = 0; cat < C; cat++) {
                    int n = (live != null ? live.get(cat) : 0)
                            + (corpse != null ? corpse.get(cat) : 0);
                    if (n > 0) out.counts[cat] += n;

                    int m = (live != null ? live.get(C + cat) : 0)
                            + (corpse != null ? corpse.get(C + cat) : 0);
                    if (m > 0) {
                        if (mobs == null) {
                            mobs = new int[C];
                            out.putMobSeed(sortedKeysIndex, mobs);
                        }
                        mobs[cat] = m;
                        out.totalMobs += m;
                    }
                }
            });
        }
    }

    private static void fabrolia$awaitCensusFanIn(
            CensusRangeTask[] tasks, int count, ParallelSpawnHelper.SpawnFanoutGate gate) {
        if (!ForkJoinTask.inForkJoinPool()) {
            boolean interrupted = Thread.interrupted();
            try {
                while (true) {
                    try {
                        RegionScheduler.throwWorkerFailureIfAny();
                    } catch (Throwable fatal) {
                        gate.publishFailure(fatal);
                    }
                    if (gate.failureOrNull() != null) {
                        for (int i = 0; i < count; i++) {
                            tasks[i].cancelBeforeRun();
                        }
                    }
                    boolean complete = true;
                    for (int i = 0; i < count; i++) {
                        if (!tasks[i].isDone()) {
                            complete = false;
                            break;
                        }
                    }
                    if (!complete) {
                        if (Thread.interrupted()) {
                            interrupted = true;
                        }
                        LockSupport.parkNanos("Fabrolia spawn-census quiescence", 25_000L);
                    }
                    if (complete) {
                        if (Thread.interrupted()) {
                            interrupted = true;
                        }
                        break;
                    }
                }
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        for (int i = 0; i < count; i++) {
            if (gate.failureOrNull() != null) {
                for (int k = 0; k < count; k++) {
                    tasks[k].cancelBeforeRun();
                }
            }
            try {
                tasks[i].join();
            } catch (Throwable encodedFailure) {
                if (gate.failureOrNull() == null) {
                    gate.publishFailure(encodedFailure);
                }
            }
        }
        try {
            RegionScheduler.throwWorkerFailureIfAny();
        } catch (Throwable fatal) {
            gate.publishFailure(fatal);
        }
        Throwable failure = gate.failureOrNull();
        if (failure != null) {
            FailStops.rethrow(failure);
        }
    }

    static Reduced fabrolia$mergeParts(long[] keys, CensusPart[] parts) {
        Reduced[] merged = new Reduced[1];
        RegionScheduler.runSuccessBodyIfHealthy(() -> {
            int seedEntryCount = 0;
            int expectedFrom = 0;
            for (CensusPart part : parts) {
                if (part == null || part.from != expectedFrom || part.to < part.from || part.to > keys.length) {
                    throw new IllegalStateException("non-contiguous census merge at " + expectedFrom);
                }
                int rangeLength = part.to - part.from;
                if (part.mobSeedSize < 0
                        || part.mobSeedSize > rangeLength
                        || (part.mobSeedByOffset != null && part.mobSeedByOffset.length != rangeLength)
                        || part.mobSeedSize > keys.length - seedEntryCount) {
                    throw new IllegalStateException("invalid census seed shape at " + part.from);
                }
                seedEntryCount += part.mobSeedSize;
                expectedFrom = part.to;
            }
            if (expectedFrom != keys.length) {
                throw new IllegalStateException("incomplete census merge " + expectedFrom + "/" + keys.length);
            }
            Object2IntOpenHashMap<MobCategory> counts = new Object2IntOpenHashMap<>(C);
            Long2ObjectOpenHashMap<int[]> mobSeed = new Long2ObjectOpenHashMap<>(Math.max(16, seedEntryCount));
            int totalMobs = 0;
            int mergedSeedEntries = 0;
            for (CensusPart part : parts) {
                for (int cat = 0; cat < C; cat++) {
                    int n = part.counts[cat];
                    if (n != 0) counts.addTo(CATEGORIES[cat], n);
                }
                int[][] byOffset = part.mobSeedByOffset;
                if (byOffset != null) {
                    for (int offset = 0; offset < byOffset.length; offset++) {
                        int[] mobs = byOffset[offset];
                        if (mobs != null) {
                            mobSeed.put(keys[part.from + offset], mobs);
                            mergedSeedEntries++;
                        }
                    }
                }
                totalMobs += part.totalMobs;
            }
            if (mergedSeedEntries != seedEntryCount) {
                throw new IllegalStateException(
                        "census seed cardinality mismatch " + mergedSeedEntries + "/" + seedEntryCount);
            }
            merged[0] = new Reduced(counts, mobSeed, totalMobs);
        });
        return merged[0];
    }

    private static final class CensusRangeTask extends RecursiveAction {
        private static final int QUEUED = 0;
        private static final int RUNNING = 1;
        private static final int TERMINAL = 2;
        private static final int CANCELLED = 3;

        private final ParallelSpawnHelper.SpawnFanoutGate gate;
        private final LevelCensus census;
        private final Long2IntConcurrentHashMap ticking;
        private final NaturalSpawner.ChunkGetter chunkGetter;
        private final long[] keys;
        private final CensusPart out;
        private final AtomicInteger state = new AtomicInteger(QUEUED);

        private CensusRangeTask(
                ParallelSpawnHelper.SpawnFanoutGate gate,
                LevelCensus census,
                Long2IntConcurrentHashMap ticking,
                NaturalSpawner.ChunkGetter chunkGetter,
                long[] keys,
                CensusPart out) {
            this.gate = gate;
            this.census = census;
            this.ticking = ticking;
            this.chunkGetter = chunkGetter;
            this.keys = keys;
            this.out = out;
        }

        @Override
        protected void compute() {
            if (!state.compareAndSet(QUEUED, RUNNING)) {
                return;
            }
            Throwable failure = null;
            try {
                gate.admitNext();
                RegionScheduler.runSuccessBodyIfHealthy(
                        () -> fabrolia$reduceRange(census, ticking, chunkGetter, keys, out, gate));
                gate.admitNext();
            } catch (Throwable thrown) {
                failure = gate.publishFailure(thrown);
            }
            state.set(TERMINAL);
            if (failure == null) {
                try {
                    RegionScheduler.commitSuccessIfHealthy(() -> {});
                } catch (Throwable terminalFailure) {
                    failure = gate.publishFailure(terminalFailure);
                }
            }
            if (failure != null) {
                FailStops.rethrow(failure);
            }
        }

        void cancelBeforeRun() {
            if (state.compareAndSet(QUEUED, CANCELLED)) {
                Throwable failure = gate.failureOrNull();
                if (failure == null) {
                    complete(null);
                } else {
                    completeExceptionally(failure);
                }
            }
        }
    }

    /** Periodic 256-gt audit: two-strike purge, reconcile, and zero-vector sweep. */
    public static void audit(ServerLevel level) {
        var em = ((ServerLevelEntityManagerAccessor) level).fabrolia$entityManager();
        var storage = ((TickingChunksAccess) em).fabrolia$sectionStorage();
        for (Entity e : SpawnIndex.getEntities(level)) {
            RegionScheduler.runSuccessBodyIfHealthy(() -> SpawnIndex.auditEntry(level, storage, e));
        }
        RegionScheduler.runSuccessBodyIfHealthy(
                () -> SpawnIndex.reconcile(level, storage));
        LevelCensus c = census(level);
        fabrolia$sweepZeroVectors(c.live, c.liveCells);
        fabrolia$sweepZeroVectors(c.corpse, c.corpseCells);
    }

    static void fabrolia$sweepZeroVectors(ConcurrentHashMap<Long, AtomicIntegerArray> map,
                                          CellIndex index) {
        for (Long key : map.keySet()) {
            RegionScheduler.runSuccessBodyIfHealthy(() ->
                    map.computeIfPresent(key, index.retainNonZero));
        }
    }
}
