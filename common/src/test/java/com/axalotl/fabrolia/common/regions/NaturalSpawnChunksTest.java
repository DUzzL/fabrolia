package com.axalotl.fabrolia.common.regions;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.util.RandomSource;
import net.minecraft.util.Util;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Per-lane natural-spawn candidate sets partition vanilla's level-wide set. */
class NaturalSpawnChunksTest {

    private static final int MAGIC_NUMBER = 17 * 17; // NaturalSpawner.MAGIC_NUMBER
    /** Chunks per grid cell side at the production shift. */
    private static final int CELL = 1 << RegionGrid.DEFAULT_SHIFT;
    /** Loaded chunks around every player: view distance 2 plus the 2-chunk FULL ring. */
    private static final int MIN_PLAYER_LOADED_RADIUS = 4;
    /** Closest two players on different islands can stand: each player's loaded ring
     *  plus {@code ISLAND_BFS_RADIUS} empty cells and one step. */
    private static final int MIN_CROSS_ISLAND_PLAYER_DISTANCE =
            MIN_PLAYER_LOADED_RADIUS + RegionizedServer.ISLAND_BFS_RADIUS * CELL + MIN_PLAYER_LOADED_RADIUS + 1;

    @Test
    void laneCountTracksSharedAndOverlappingPlayerChunks() {
        LongArrayList players = new LongArrayList();
        assertEquals(0, NaturalSpawnChunks.count(players));
        players.add(ChunkPos.pack(-6, 2));
        assertEquals(MAGIC_NUMBER, NaturalSpawnChunks.count(players));
        players.add(ChunkPos.pack(-6, 2));
        assertEquals(MAGIC_NUMBER, NaturalSpawnChunks.count(players));
        players.add(ChunkPos.pack(-2, 2));
        assertEquals(17 * 21, NaturalSpawnChunks.count(players));
    }

    @Test
    void islandEdgePlayerCountsChunksBeyondTheIslandExactlyLikeVanilla() {
        // One player standing on the last loaded chunk of an island: vanilla's
        // naturalSpawnChunkCounter still counts the full 17×17 square, including
        // the unloaded gap chunks past the island edge.
        int edge = CELL - 1;
        LongOpenHashSet set = NaturalSpawnChunks.candidates(
                LongArrayList.of(ChunkPos.pack(edge, 3)).iterator());
        assertEquals(MAGIC_NUMBER, set.size());
        int r = NaturalSpawnChunks.RADIUS;
        assertTrue(set.contains(ChunkPos.pack(edge + r, 3 + r)), "corner of the square");
        assertTrue(set.contains(ChunkPos.pack(edge - r, 3 - r)));
        assertFalse(set.contains(ChunkPos.pack(edge + r + 1, 3)), "distance 9 is outside the tracker");
        assertFalse(set.contains(ChunkPos.pack(edge, 3 + r + 1)));
    }

    @Test
    void overlappingPlayersOnOneIslandCountEachChunkOnce() {
        LongOpenHashSet set = NaturalSpawnChunks.candidates(
                LongArrayList.of(ChunkPos.pack(0, 0), ChunkPos.pack(4, 0)).iterator());
        // 17 rows × (17 + 4) columns
        assertEquals(17 * 21, set.size());
    }

    @Test
    void playersOnSeparatedIslandsPartitionVanillasCount() {
        // The partition is exact only because the island separation exceeds the
        // tracker's reach: two radius-8 squares are disjoint iff their centres
        // are more than 16 chunks apart.
        assertTrue(MIN_CROSS_ISLAND_PLAYER_DISTANCE > 2 * NaturalSpawnChunks.RADIUS,
                "grid shift " + RegionGrid.DEFAULT_SHIFT + " with BFS radius "
                        + RegionizedServer.ISLAND_BFS_RADIUS + " cannot separate spawn squares");
        int a = CELL - 1;
        int b = a + MIN_CROSS_ISLAND_PLAYER_DISTANCE;
        LongOpenHashSet setA = NaturalSpawnChunks.candidates(
                LongArrayList.of(ChunkPos.pack(a, 0)).iterator());
        LongOpenHashSet setB = NaturalSpawnChunks.candidates(
                LongArrayList.of(ChunkPos.pack(b, 0)).iterator());
        LongOpenHashSet level = NaturalSpawnChunks.candidates(
                LongArrayList.of(ChunkPos.pack(a, 0), ChunkPos.pack(b, 0)).iterator());
        LongOpenHashSet overlap = new LongOpenHashSet(setA);
        overlap.retainAll(setB);
        assertTrue(overlap.isEmpty());
        assertEquals(level.size(), setA.size() + setB.size());
        assertEquals(2 * MAGIC_NUMBER, level.size());
        // One chunk closer and the squares would touch: the bound is tight.
        LongOpenHashSet closer = NaturalSpawnChunks.candidates(
                LongArrayList.of(ChunkPos.pack(b - 1, 0)).iterator());
        closer.retainAll(setA);
        assertFalse(closer.isEmpty());
    }

    @Test
    void ownedCellsFollowLiveCoreAndHaloChangesWithoutRewritingEarlierPasses() {
        var memo = new NaturalSpawnChunks.Memo();
        var proposed = LongArrayList.of(8, -5, 9, 12);
        var first = memo.resolveCells(proposed.iterator(), proposed.size(), cell -> cell != 9);
        assertArrayEquals(new long[]{8, -5, 12}, first.ordered().toLongArray());
        assertFalse(first.contains(9));
        assertTrue(first.contains(12));
        assertThrows(UnsupportedOperationException.class, () -> first.ordered().set(0, 9L));

        // Same core/halo inputs: the actual Region owner can be healed in the
        // middle of a topology generation, and a different cell can go away.
        var healed = memo.resolveCells(proposed.iterator(), proposed.size(), cell -> cell != 12);
        assertArrayEquals(new long[]{8, -5, 9}, healed.ordered().toLongArray());
        assertTrue(healed.contains(9));
        assertFalse(healed.contains(12));
        assertArrayEquals(new long[]{8, -5, 12}, first.ordered().toLongArray());

        var split = memo.resolveCells(proposed.iterator(), proposed.size(), cell -> cell == 8);
        assertArrayEquals(new long[]{8}, split.ordered().toLongArray());
        var merged = memo.resolveCells(proposed.iterator(), proposed.size(), cell -> true);
        assertArrayEquals(new long[]{8, -5, 9, 12}, merged.ordered().toLongArray());
        proposed.set(0, 12L);
        proposed.set(3, 8L);
        var reordered = memo.resolveCells(proposed.iterator(), proposed.size(), cell -> true);
        assertArrayEquals(new long[]{12, -5, 9, 8}, reordered.ordered().toLongArray());
        assertArrayEquals(new long[]{8, -5, 9, 12}, merged.ordered().toLongArray());
    }

    @Test
    void unchangedOuterOwnershipScanKeepsItsCutAcrossNestedReplacement() {
        var memo = new NaturalSpawnChunks.Memo();
        var proposed = LongArrayList.of(8, -5, 9);
        memo.resolveCells(proposed.iterator(), proposed.size(), cell -> true);

        var outer = memo.resolveCells(proposed.iterator(), proposed.size(), cell -> {
            if (cell == -5) {
                var nested = memo.resolveCells(proposed.iterator(), proposed.size(), key -> key == 9);
                assertArrayEquals(new long[]{9}, nested.ordered().toLongArray());
            }
            return true;
        });

        assertArrayEquals(new long[]{8, -5, 9}, outer.ordered().toLongArray());
        assertTrue(outer.contains(-5));
    }

    @Test
    void memoPreservesPreShuffleOrderAcrossPlayerChanges() {
        var memo = new NaturalSpawnChunks.Memo();
        var players = new LongArrayList();
        assertPassMatchesBeforeAndAfterShuffle(memo, players);

        players.add(ChunkPos.pack(-4, 5));
        players.add(ChunkPos.pack(1, -3));
        players.add(ChunkPos.pack(-4, 5));
        assertPassMatchesBeforeAndAfterShuffle(memo, players); // overlap, zero, duplicates
        assertPassMatchesBeforeAndAfterShuffle(memo, players); // same counted keys, e.g. intra-chunk move

        players.set(0, ChunkPos.pack(1, -3));
        players.set(1, ChunkPos.pack(-4, 5)); // same square union, different input order
        assertPassMatchesBeforeAndAfterShuffle(memo, players);
        players.set(1, ChunkPos.pack(151, -127)); // teleport; the original key still has a player
        assertPassMatchesBeforeAndAfterShuffle(memo, players);

        players.clear();
        for (int i = 0; i < 40; i++) {
            players.add(ChunkPos.pack(i * 19 - 400, 71 - (i % 5) * 23));
        }
        assertPassMatchesBeforeAndAfterShuffle(memo, players); // large, multiple rehashes
        assertPassMatchesBeforeAndAfterShuffle(memo, players);
        players.add(ChunkPos.pack(1_100, -350));
        for (int i = 0; i < 9; i++) {
            players.add(ChunkPos.pack(1_200 + 19 * i, -350));
        }
        assertPassMatchesBeforeAndAfterShuffle(memo, players); // above retention ceiling
        players.clear();
        assertPassMatchesBeforeAndAfterShuffle(memo, players);
    }

    @Test
    void packedCrowdPreservesFirstOccurrenceOrderAndShuffleAcrossTheMemoLimit() {
        var memo = new NaturalSpawnChunks.Memo();
        var players = new LongArrayList();
        for (int i = 0; i < 512; i++) {
            int cell = (i * 43) & 63;
            players.add(ChunkPos.pack((cell & 7) - 4, (cell >> 3) - 4));
            if (i == 127 || i == 128) assertPassMatchesBeforeAndAfterShuffle(memo, players);
        }
        assertEquals(24 * 24, NaturalSpawnChunks.count(players));
        assertPassMatchesBeforeAndAfterShuffle(memo, players);
        long first = players.removeLong(0);
        players.add(first);
        assertPassMatchesBeforeAndAfterShuffle(memo, players);
        players.set(330, ChunkPos.pack(29, -147));
        assertPassMatchesBeforeAndAfterShuffle(memo, players);
    }

    @Test
    void inFlightSequenceSurvivesReentryAndCallerMutations() {
        var memo = new NaturalSpawnChunks.Memo();
        var players = LongArrayList.of(ChunkPos.pack(-1, -1), ChunkPos.pack(3, 0));
        var expected = preCacheOrder(players);
        var inFlight = memo.expand(players);
        var observed = new LongArrayList(inFlight.size());
        var iterator = inFlight.iterator();
        assertEquals(expected.getLong(0), iterator.nextLong());
        assertThrows(UnsupportedOperationException.class, iterator::remove);
        observed.add(expected.getLong(0));
        for (int i = 1; iterator.hasNext(); i++) {
            if (i == 9) {
                // Simulate a callback replacing the memo while a previous pass
                // is consuming its own local result.
                players.set(0, ChunkPos.pack(200, 300));
                assertPassMatchesBeforeAndAfterShuffle(memo, players);
                players.clear();
            }
            observed.add(iterator.nextLong());
        }
        assertEquals(expected, observed);
        assertPassMatchesBeforeAndAfterShuffle(memo, players);
    }

    private static void assertPassMatchesBeforeAndAfterShuffle(NaturalSpawnChunks.Memo memo,
                                                               LongArrayList players) {
        var expected = preCacheOrder(players);
        var sequence = memo.expand(players);
        var observed = new LongArrayList(sequence.size());
        var iterator = sequence.iterator();
        while (iterator.hasNext()) observed.add(iterator.nextLong());
        assertEquals(expected, observed, "pre-shuffle sequence, including off-island keys");

        // A live predicate may filter a different subset without a geometry
        // change. The same ordered subsequence must consume the same RNG.
        for (int shift = 0; shift < 2; shift++) {
            var oldAccepted = filterLive(expected, shift);
            var newAccepted = filterLive(observed, shift);
            var oldRandom = RandomSource.create(202603L);
            var newRandom = RandomSource.create(202603L);
            Util.shuffle(oldAccepted, oldRandom);
            Util.shuffle(newAccepted, newRandom);
            assertEquals(oldAccepted, newAccepted);
            assertEquals(oldRandom.nextLong(), newRandom.nextLong());
        }
    }

    private static LongArrayList filterLive(LongArrayList keys, int shift) {
        var accepted = new LongArrayList();
        for (int i = 0; i < keys.size(); i++) {
            long key = keys.getLong(i);
            if (Math.floorMod(ChunkPos.getX(key) + 2 * ChunkPos.getZ(key) + shift, 3) == 0) {
                accepted.add(key);
            }
        }
        return accepted;
    }

    /** Characterization of the old island loop, independent of candidates and Memo. */
    private static LongArrayList preCacheOrder(LongArrayList orderedPlayers) {
        var old = new LongOpenHashSet(289);
        for (int i = 0; i < orderedPlayers.size(); i++) {
            long center = orderedPlayers.getLong(i);
            int x = ChunkPos.getX(center);
            int z = ChunkPos.getZ(center);
            for (int dx = -8; dx <= 8; dx++) {
                for (int dz = -8; dz <= 8; dz++) {
                    old.add(ChunkPos.pack(x + dx, z + dz));
                }
            }
        }
        var keys = new LongArrayList(old.size());
        var iterator = old.iterator();
        while (iterator.hasNext()) keys.add(iterator.nextLong());
        return keys;
    }
}
