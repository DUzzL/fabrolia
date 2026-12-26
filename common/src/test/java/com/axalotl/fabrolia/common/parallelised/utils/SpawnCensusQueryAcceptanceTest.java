package com.axalotl.fabrolia.common.parallelised.utils;

import com.axalotl.fabrolia.api.fastutil.Long2IntConcurrentHashMap;
import com.axalotl.fabrolia.common.regions.CompletedChunkLevels;
import com.axalotl.fabrolia.common.regions.RegionGrid;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.testsupport.TestSources;
import it.unimi.dsi.fastutil.longs.AbstractLongList;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongImmutableList;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.NaturalSpawner;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.function.BiFunction;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

@Isolated
class SpawnCensusQueryAcceptanceTest {
    private final Field[] fields = new Field[3];
    private final Object[] previous = new Object[3];

    @BeforeAll
    static void bootstrapMinecraft() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    @BeforeEach
    void isolateFailureAuthority() throws Exception {
        String[] names = {"pool", "transitionPool", "orphanFatalFailure"};
        for (int i = 0; i < names.length; i++) {
            fields[i] = RegionScheduler.class.getDeclaredField(names[i]);
            fields[i].setAccessible(true);
            previous[i] = fields[i].get(null);
            fields[i].set(null, null);
        }
    }

    @AfterEach
    void restoreFailureAuthority() throws Exception {
        for (int i = 0; i < fields.length; i++) fields[i].set(null, previous[i]);
    }

    @Test
    void eachQueryResetsAcceptanceAndReadsVectorsAndTickingAfterTheQuery() {
        SpawnCensus.LevelCensus census = new SpawnCensus.LevelCensus();
        census.live.put(SpawnCensus.fabrolia$mapKey(1L), vector(2, 1));
        census.corpse.put(SpawnCensus.fabrolia$mapKey(1L), vector(30, 20));
        census.live.put(SpawnCensus.fabrolia$mapKey(2L), vector(100, 100));
        census.live.put(SpawnCensus.fabrolia$mapKey(3L), vector(9, 9));
        census.corpse.put(SpawnCensus.fabrolia$mapKey(3L), vector(6, 6));
        Long2IntConcurrentHashMap ticking = new Long2IntConcurrentHashMap();
        List<Long> queries = new ArrayList<>();
        NaturalSpawner.ChunkGetter getter = (key, accepted) -> {
            queries.add(key);
            if (key == 2L) return;
            if (key == 3L) {
                census.live.put(SpawnCensus.fabrolia$mapKey(3L), vector(4, 4));
                ticking.put(3L, 1);
            }
            // The census callback records eligibility only; it does not inspect a chunk.
            accepted.accept(null);
        };
        long[] keys = {1, 2, 3};
        SpawnCensus.CensusPart part = new SpawnCensus.CensusPart(0, keys.length);
        SpawnCensus.fabrolia$reduceRange(census, ticking, getter, keys, part, null);
        SpawnCensus.Reduced result = SpawnCensus.fabrolia$mergeParts(keys, new SpawnCensus.CensusPart[] {part});

        assertEquals(List.of(1L, 2L, 3L), queries);
        assertEquals(12, result.counts().getInt(MobCategory.values()[0]));
        assertEquals(11, result.totalMobs());
        assertEquals(1, result.mobSeed().get(1L)[0]);
        assertFalse(result.mobSeed().containsKey(2L));
        assertEquals(10, result.mobSeed().get(3L)[0]);
    }

    /** C2ME's view distance without ticking: its chunks are full, but their mobs stay out of the mob cap. */
    @Test
    void mobsOfChunksOnlyC2meLoadsDoNotCount() throws Exception {
        long simulated = ChunkPos.pack(3, -4), border = ChunkPos.pack(4, -4), seenOnly = ChunkPos.pack(5, -4);
        List<Long> queried = new ArrayList<>();
        NaturalSpawner.ChunkGetter fullChunks = (key, output) -> queried.add(key);

        var c2me = new CompletedChunkLevels.Builder((byte) 34);
        c2me.set(simulated, (byte) 31);
        c2me.set(border, (byte) 33);
        NaturalSpawner.ChunkGetter counted = ParallelSpawnHelper.censusChunks(c2me.publish(), fullChunks);
        for (long key : new long[]{simulated, border, seenOnly}) counted.query(key, chunk -> {});
        assertEquals(List.of(simulated, border), queried);

        assertSame(fullChunks, ParallelSpawnHelper.censusChunks(new CompletedChunkLevels.Builder((byte) 33).publish(),
                fullChunks), "vanilla counts every full chunk");

        String source = TestSources.repoSource("common/src/main/java/com/axalotl/fabrolia/common/parallelised/utils/"
                + "ParallelSpawnHelper.java");
        assertTrue(source.contains("chunkGetter = censusChunks(simulationLevels(level), fullChunks);"));
        assertTrue(source.contains("laneGetter = censusChunks(simulationLevels(level), laneChunks);"));
    }

    @Test
    void failedQueryIsTheExactWinnerAndCannotAdvanceToAnotherKey() {
        SpawnCensus.LevelCensus census = new SpawnCensus.LevelCensus();
        census.live.put(SpawnCensus.fabrolia$mapKey(1L), vector(2, 1));
        RuntimeException failure = new RuntimeException("query failed");
        List<Long> queries = new ArrayList<>();
        NaturalSpawner.ChunkGetter getter = (key, accepted) -> {
            queries.add(key);
            if (key == 2L) throw failure;
            accepted.accept(null);
        };
        SpawnCensus.CensusPart part = new SpawnCensus.CensusPart(0, 3);
        assertSame(failure, assertThrows(RuntimeException.class, () ->
                SpawnCensus.fabrolia$reduceRange(census, new Long2IntConcurrentHashMap(),
                        getter, new long[]{1, 2, 3}, part, null)));
        assertEquals(List.of(1L, 2L), queries);
        assertEquals(2, part.counts[0]);
        assertSame(failure, assertThrows(Throwable.class, RegionScheduler::throwWorkerFailureIfAny));
    }

    @Test
    void collidingSignedChunkKeysReachTheNativeQueriesAndSweepInOriginalCoordinates() {
        var census = new SpawnCensus.LevelCensus();
        int liveMob = 1 | 4 | (MobCategory.MONSTER.ordinal() << 3);
        int corpseMob = 2 | 4 | (MobCategory.MONSTER.ordinal() << 3);
        var cells = new LongArrayList();
        var ticking = new Long2IntConcurrentHashMap();
        long[] keys = new long[65];
        for (int i = 0; i < keys.length; i++) {
            long key = ChunkPos.pack(i - 32, i - 32);
            keys[i] = key;
            cells.add(SpawnCensus.CELL_GRID.keyFor(key));
            applyAt(census, key, liveMob, 1);
            applyAt(census, key, corpseMob, 1);
            if ((i & 1) == 0) ticking.put(key, 1);
        }
        assertArrayEquals(keys, SpawnCensus.fabrolia$snapshotKeys(census));
        assertArrayEquals(keys, SpawnCensus.fabrolia$snapshotCellKeys(census, cells));

        var observed = new LongArrayList();
        var part = new SpawnCensus.CensusPart(0, keys.length);
        SpawnCensus.fabrolia$reduceRange(census, ticking, (key, accept) -> {
            observed.add(key);
            if (key != 0L) accept.accept(null);
        }, keys, part, null);
        var result = SpawnCensus.fabrolia$mergeParts(keys, new SpawnCensus.CensusPart[]{part});
        assertArrayEquals(keys, observed.toLongArray());
        assertEquals(96, result.totalMobs());
        assertEquals(96, result.counts().getInt(MobCategory.MONSTER));
        assertFalse(result.mobSeed().containsKey(0L));
        assertEquals(2, result.mobSeed().get(ChunkPos.pack(-32, -32))[MobCategory.MONSTER.ordinal()]);
        assertEquals(1, result.mobSeed().get(ChunkPos.pack(-31, -31))[MobCategory.MONSTER.ordinal()]);

        for (long key : keys) {
            applyAt(census, key, liveMob, -1);
            applyAt(census, key, corpseMob, -1);
        }
        applyAt(census, keys[0], corpseMob, 1);
        sweep(census.live, census.liveCells);
        sweep(census.corpse, census.corpseCells);
        assertArrayEquals(new long[]{keys[0]}, SpawnCensus.fabrolia$snapshotKeys(census));
        assertArrayEquals(new long[]{keys[0]}, SpawnCensus.fabrolia$snapshotCellKeys(census, cells));
    }

    @Test
    void zeroSweepCannotDiscardAReaddedContribution() throws Exception {
        SpawnCensus.LevelCensus census = new SpawnCensus.LevelCensus();
        PausingVectors vectors = installVectors(census, false, false);
        int mob = 1 | 4 | (MobCategory.MONSTER.ordinal() << 3);
        int nonMob = 1 | (MobCategory.MONSTER.ordinal() << 3);
        apply(census, mob, 1);
        apply(census, mob, -1);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            vectors.armed.set(true);
            Future<?> sweep = worker.submit(() -> sweep(vectors, census.liveCells));
            assertTrue(vectors.paused.await(10, TimeUnit.SECONDS));
            apply(census, mob, 1);
            apply(census, nonMob, 1);
            vectors.resume.countDown();
            sweep.get(10, TimeUnit.SECONDS);
            assertCounts(census, 2, 1);
            assertArrayEquals(new long[]{1L}, indexedKeys(census));

            apply(census, mob, -1);
            sweep(vectors, census.liveCells);
            assertCounts(census, 1, 0);
            apply(census, nonMob, -1);
            sweep(vectors, census.liveCells);
            assertTrue(vectors.isEmpty());
            assertArrayEquals(new long[0], indexedKeys(census));
        } finally {
            vectors.resume.countDown();
            worker.shutdownNow();
            assertTrue(worker.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    @Test
    void contributionCannotLandInAVectorDetachedBySweep() throws Exception {
        SpawnCensus.LevelCensus census = new SpawnCensus.LevelCensus();
        PausingVectors vectors = installVectors(census, true, true);
        int mob = 2 | 4 | (MobCategory.MONSTER.ordinal() << 3);
        apply(census, mob, 1);
        apply(census, mob, -1);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            vectors.armed.set(true);
            Future<?> update = worker.submit(() -> apply(census, mob, 1));
            assertTrue(vectors.paused.await(10, TimeUnit.SECONDS));
            sweep(vectors, census.corpseCells);
            assertTrue(vectors.isEmpty());
            vectors.resume.countDown();
            update.get(10, TimeUnit.SECONDS);
            assertCounts(census, 1, 1);
            assertArrayEquals(new long[]{1L}, indexedKeys(census),
                    "a vector re-created after the sweep is indexed again");

            apply(census, mob, -1);
            sweep(vectors, census.corpseCells);
            assertTrue(vectors.isEmpty());
            assertArrayEquals(new long[0], indexedKeys(census));
        } finally {
            vectors.resume.countDown();
            worker.shutdownNow();
            assertTrue(worker.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    @Test
    void islandSnapshotReadsExactlyItsOwnCellsLiveAndCorpseKeys() {
        SpawnCensus.LevelCensus census = new SpawnCensus.LevelCensus();
        int side = 1 << RegionGrid.DEFAULT_SHIFT;
        int live = 1 | (MobCategory.MONSTER.ordinal() << 3);
        int corpse = 2 | (MobCategory.MONSTER.ordinal() << 3);
        long a = net.minecraft.world.level.ChunkPos.pack(-1, -1);              // cell (-1,-1)
        long b = net.minecraft.world.level.ChunkPos.pack(-side, 0);            // cell (-1, 0)
        long c = net.minecraft.world.level.ChunkPos.pack(side - 1, side - 1);  // cell ( 0, 0)
        long d = net.minecraft.world.level.ChunkPos.pack(side, side - 1);      // cell ( 1, 0)
        long e = net.minecraft.world.level.ChunkPos.pack(-side - 1, -side - 1);// cell (-2,-2)
        applyAt(census, a, live, 1);
        applyAt(census, b, corpse, 1);
        applyAt(census, c, live, 1);
        applyAt(census, c, corpse, 1);
        applyAt(census, d, live, 1);
        applyAt(census, e, corpse, 1);

        var own = LongImmutableList.of(SpawnCensus.CELL_GRID.keyFor(a), SpawnCensus.CELL_GRID.keyFor(c),
                SpawnCensus.CELL_GRID.keyFor(e));
        long[] expected = {a, c, e};
        java.util.Arrays.sort(expected);
        assertArrayEquals(expected, SpawnCensus.fabrolia$snapshotCellKeys(census, own));
    }

    @Test
    void islandSnapshotSortsDenseAndSparseRowsAcrossSignedChunkKeyBoundaries() {
        var census = new SpawnCensus.LevelCensus();
        int side = 1 << RegionGrid.DEFAULT_SHIFT;
        int live = 1 | (MobCategory.MONSTER.ordinal() << 3);
        int corpse = 2 | (MobCategory.MONSTER.ordinal() << 3);
        var expected = new LongArrayList();
        var cells = new LongArrayList();
        cells.add(ChunkPos.pack(18, -23)); // unoccupied neighbor
        int min = Integer.MIN_VALUE;
        int maxBase = Integer.MAX_VALUE - (side - 1);
        int[][] bases = {{min, maxBase}, {maxBase, min}, {-side, -side}, {-side, 0}, {0, 0},
                {min, min}, {0, min}, {-side, min}, {maxBase, maxBase}};
        for (int[] base : bases) {
            for (int z = 0; z < side; z++) {
                for (int x = 0; x < side; x++) {
                    // Leave holes, including two empty rows of one cell that
                    // shares a band with another occupied cell.
                    if (base[0] == -side && base[1] == 0 && (z < 2 || (x + z) % 3 == 0)) continue;
                    long key = ChunkPos.pack(base[0] + x, base[1] + z);
                    if ((x & 1) == 0) applyAt(census, key, live, 1);
                    if ((x & 1) != 0 || z == side - 1) applyAt(census, key, corpse, 1);
                    expected.add(key);
                }
            }
            long cell = ChunkPos.pack(Math.floorDiv(base[0], side), Math.floorDiv(base[1], side));
            cells.add(cell);
            cells.add(cell);
        }
        long[] sorted = expected.toLongArray();
        java.util.Arrays.sort(sorted);
        assertArrayEquals(sorted, SpawnCensus.fabrolia$snapshotCellKeys(census, cells));
        assertArrayEquals(new long[0], SpawnCensus.fabrolia$snapshotCellKeys(census, LongImmutableList.of()));
        assertArrayEquals(new long[0], SpawnCensus.fabrolia$snapshotCellKeys(census,
                LongImmutableList.of(ChunkPos.pack(18, -23))));
    }

    @Test
    void repeatedCellKeepsBothVisitsWhenTheFirstHolderWasDetached() {
        assertRepeatedCellKeepsBothVisits(false);
        assertRepeatedCellKeepsBothVisits(true);
    }

    private static void assertRepeatedCellKeepsBothVisits(boolean denseNeighbor) {
        var census = new SpawnCensus.LevelCensus();
        int side = 1 << RegionGrid.DEFAULT_SHIFT;
        int live = 1 | (MobCategory.MONSTER.ordinal() << 3);
        long first = ChunkPos.pack(-side, -1);
        long next = ChunkPos.pack(-1, -1); // same cell, high bit
        long cell = ChunkPos.pack(-1, -1);
        applyAt(census, first, live, 1);
        var expected = new LongArrayList();
        if (denseNeighbor) {
            for (int x = 0; x < side; x++) {
                long key = ChunkPos.pack(x, -1);
                applyAt(census, key, live, 1);
                expected.add(key);
            }
        }
        expected.add(first);
        expected.add(next);
        var cells = new AbstractLongList() {
            @Override public int size() {
                return denseNeighbor ? 4 : 3;
            }

            @Override public long getLong(int index) {
                if (index == 1) {
                    applyAt(census, first, live, -1);
                    sweep(census.live, census.liveCells);
                    applyAt(census, next, live, 1);
                } else if (index == 2) {
                    applyAt(census, next, live, -1);
                    sweep(census.live, census.liveCells);
                    applyAt(census, first, live, 1);
                }
                if (index == 3) return ChunkPos.pack(0, -1);
                return cell;
            }
        };
        assertArrayEquals(expected.toLongArray(), SpawnCensus.fabrolia$snapshotCellKeys(census, cells));
        assertArrayEquals(new long[]{first},
                SpawnCensus.fabrolia$snapshotCellKeys(census, LongImmutableList.of(cell)));
    }

    @Test
    void cellIndexEqualsLedgerKeySetAfterConcurrentUpdatesAndSweeps() throws Exception {
        SpawnCensus.LevelCensus census = new SpawnCensus.LevelCensus();
        int live = 1 | (MobCategory.MONSTER.ordinal() << 3);
        int corpse = 2 | (MobCategory.MONSTER.ordinal() << 3);
        // 48 chunks over 12 cells on both sides of the origin.
        long[] keys = new long[48];
        for (int i = 0; i < keys.length; i++) {
            keys[i] = net.minecraft.world.level.ChunkPos.pack((i % 8) * 5 - 20, (i / 8) * 5 - 15);
        }
        int writers = 4;
        ExecutorService pool = Executors.newFixedThreadPool(writers + 1);
        AtomicBoolean writing = new AtomicBoolean(true);
        try {
            List<Future<int[][]>> outstanding = new ArrayList<>();
            for (int w = 0; w < writers; w++) {
                long seed = 0x5EED0000L + w;
                outstanding.add(pool.submit(() -> {
                    java.util.Random random = new java.util.Random(seed);
                    int[][] net = new int[2][keys.length];
                    ArrayList<int[]> held = new ArrayList<>();
                    for (int op = 0; op < 4000; op++) {
                        int k = random.nextInt(keys.length);
                        int kind = random.nextInt(2);
                        applyAt(census, keys[k], kind == 0 ? live : corpse, 1);
                        net[kind][k]++;
                        held.add(new int[]{kind, k});
                        if (random.nextInt(10) < 6) {
                            int[] gone = held.remove(random.nextInt(held.size()));
                            applyAt(census, keys[gone[1]], gone[0] == 0 ? live : corpse, -1);
                            net[gone[0]][gone[1]]--;
                        }
                    }
                    return net;
                }));
            }
            Future<?> sweeper = pool.submit(() -> {
                while (writing.get()) {
                    sweep(census.live, census.liveCells);
                    sweep(census.corpse, census.corpseCells);
                }
            });
            int[][] total = new int[2][keys.length];
            for (Future<int[][]> f : outstanding) {
                int[][] net = f.get(60, TimeUnit.SECONDS);
                for (int kind = 0; kind < 2; kind++) {
                    for (int k = 0; k < keys.length; k++) total[kind][k] += net[kind][k];
                }
            }
            writing.set(false);
            sweeper.get(60, TimeUnit.SECONDS);
            sweep(census.live, census.liveCells);
            sweep(census.corpse, census.corpseCells);

            java.util.TreeSet<Long> expected = new java.util.TreeSet<>();
            java.util.TreeSet<Long> expectedLive = new java.util.TreeSet<>();
            java.util.TreeSet<Long> expectedCorpse = new java.util.TreeSet<>();
            for (int k = 0; k < keys.length; k++) {
                if (total[0][k] != 0) expectedLive.add(keys[k]);
                if (total[1][k] != 0) expectedCorpse.add(keys[k]);
            }
            expected.addAll(expectedLive);
            expected.addAll(expectedCorpse);
            assertEquals(expectedLive, positions(census.live));
            assertEquals(expectedCorpse, positions(census.corpse));
            var cells = LongImmutableList.of(java.util.Arrays.stream(keys)
                    .map(SpawnCensus.CELL_GRID::keyFor).distinct().toArray());
            assertArrayEquals(expected.stream().mapToLong(Long::longValue).toArray(),
                    SpawnCensus.fabrolia$snapshotCellKeys(census, cells),
                    "the per-cell index must mirror the ledger key sets exactly");
        } finally {
            writing.set(false);
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    private static java.util.Set<Long> positions(ConcurrentHashMap<Long, AtomicIntegerArray> vectors) {
        var positions = new java.util.TreeSet<Long>();
        for (Long key : vectors.keySet()) positions.add(SpawnCensus.fabrolia$position(key));
        return positions;
    }

    private static PausingVectors installVectors(
            SpawnCensus.LevelCensus census, boolean corpse, boolean pauseWriter) throws Exception {
        PausingVectors vectors = new PausingVectors(pauseWriter);
        Field field = SpawnCensus.LevelCensus.class.getDeclaredField(corpse ? "corpse" : "live");
        field.setAccessible(true);
        field.set(census, vectors);
        return vectors;
    }

    private static void apply(SpawnCensus.LevelCensus census, int state, int sign) {
        applyAt(census, 1L, state, sign);
    }

    private static void applyAt(SpawnCensus.LevelCensus census, long chunkKey, int state, int sign) {
        invokeCensus("fabrolia$apply",
                new Class<?>[]{SpawnCensus.LevelCensus.class, long.class, int.class, int.class},
                census, chunkKey, state, sign);
    }

    private static void sweep(ConcurrentHashMap<Long, AtomicIntegerArray> vectors,
                              SpawnCensus.CellIndex index) {
        SpawnCensus.fabrolia$sweepZeroVectors(vectors, index);
    }

    /** The ledger keys an island lane owning chunk 1's cell would snapshot. */
    private static long[] indexedKeys(SpawnCensus.LevelCensus census) {
        return SpawnCensus.fabrolia$snapshotCellKeys(census,
                LongImmutableList.of(SpawnCensus.CELL_GRID.keyFor(1L)));
    }

    private static void invokeCensus(String name, Class<?>[] parameterTypes, Object... arguments) {
        try {
            Method method = SpawnCensus.class.getDeclaredMethod(name, parameterTypes);
            method.setAccessible(true);
            method.invoke(null, arguments);
        } catch (InvocationTargetException failure) {
            throw new AssertionError(failure.getCause());
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
    }

    private static void assertCounts(SpawnCensus.LevelCensus census, int entities, int mobs) {
        Long2IntConcurrentHashMap ticking = new Long2IntConcurrentHashMap();
        ticking.put(1L, 1);
        long[] keys = {1L};
        SpawnCensus.CensusPart part = new SpawnCensus.CensusPart(0, keys.length);
        SpawnCensus.fabrolia$reduceRange(
                census, ticking, (key, accepted) -> accepted.accept(null), keys, part, null);
        SpawnCensus.Reduced result = SpawnCensus.fabrolia$mergeParts(keys, new SpawnCensus.CensusPart[] {part});
        assertEquals(entities, result.counts().getInt(MobCategory.MONSTER));
        assertEquals(mobs, result.totalMobs());
        if (mobs == 0) {
            assertFalse(result.mobSeed().containsKey(1L));
        } else {
            assertEquals(mobs, result.mobSeed().get(1L)[MobCategory.MONSTER.ordinal()]);
        }
    }

    /** Gates the competing operation at the map boundary, not inside its key lock. */
    private static final class PausingVectors extends ConcurrentHashMap<Long, AtomicIntegerArray> {
        final AtomicBoolean armed = new AtomicBoolean();
        final CountDownLatch paused = new CountDownLatch(1);
        final CountDownLatch resume = new CountDownLatch(1);
        final boolean pauseWriter;

        PausingVectors(boolean pauseWriter) {
            this.pauseWriter = pauseWriter;
        }

        private void pause(boolean writer) {
            if (writer != pauseWriter || !armed.compareAndSet(true, false)) return;
            paused.countDown();
            try {
                if (!resume.await(10, TimeUnit.SECONDS)) {
                    throw new AssertionError("census interleaving was not released");
                }
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new AssertionError(failure);
            }
        }

        @Override
        public AtomicIntegerArray computeIfAbsent(
                Long key, Function<? super Long, ? extends AtomicIntegerArray> mappingFunction) {
            AtomicIntegerArray vector = super.computeIfAbsent(key, mappingFunction);
            pause(true);
            return vector;
        }

        @Override
        public AtomicIntegerArray compute(Long key,
                BiFunction<? super Long, ? super AtomicIntegerArray, ? extends AtomicIntegerArray> function) {
            pause(true);
            return super.compute(key, function);
        }

        @Override
        public boolean remove(Object key, Object value) {
            pause(false);
            return super.remove(key, value);
        }

        @Override
        public AtomicIntegerArray computeIfPresent(Long key,
                BiFunction<? super Long, ? super AtomicIntegerArray, ? extends AtomicIntegerArray> function) {
            pause(false);
            return super.computeIfPresent(key, function);
        }
    }

    private static AtomicIntegerArray vector(int entities, int mobs) {
        int categories = MobCategory.values().length;
        AtomicIntegerArray result = new AtomicIntegerArray(2 * categories);
        result.set(0, entities);
        result.set(categories, mobs);
        return result;
    }
}
