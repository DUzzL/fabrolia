package com.axalotl.fabrolia.common.regions;

import it.unimi.dsi.fastutil.Hash;
import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongArrays;
import it.unimi.dsi.fastutil.longs.LongImmutableList;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongIterators;
import it.unimi.dsi.fastutil.longs.LongList;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.world.level.ChunkPos;

import java.util.function.LongPredicate;

/**
 * Per-lane natural-spawn candidate chunks (Chebyshev radius {@link #RADIUS}).
 * Players of two islands are more than 16 chunks apart (at least 8 empty chunks and 4 loaded ones around each),
 * so per-lane squares partition vanilla's set exactly.
 */
public final class NaturalSpawnChunks {

    /** {@code FixedPlayerDistanceChunkTracker(8)}: 17×17 = 289 chunks per player. */
    public static final int RADIUS = 8;
    private static final int CHUNKS_PER_PLAYER = (2 * RADIUS + 1) * (2 * RADIUS + 1);

    private NaturalSpawnChunks() {}

    public static int count(LongList playerChunkKeys) {
        return switch (playerChunkKeys.size()) {
            case 0 -> 0;
            case 1 -> CHUNKS_PER_PLAYER;
            default -> candidates(centers(playerChunkKeys).iterator()).size();
        };
    }

    // Preserve first-occurrence order: table iteration order feeds the shuffle.
    private static LongList centers(LongList players) {
        if (players.size() <= Memo.MAX_RETAINED_CENTERS) return players;
        LongLinkedOpenHashSet distinct = new LongLinkedOpenHashSet();
        for (int i = 0, n = players.size(); i < n; i++) distinct.add(players.getLong(i));
        return LongArrayList.wrap(distinct.toLongArray());
    }

    /** Union of the radius-8 squares around {@code playerChunkKeys}. */
    public static LongOpenHashSet candidates(LongIterator playerChunkKeys) {
        if (!playerChunkKeys.hasNext()) {
            return new LongOpenHashSet(0);
        }
        LongOpenHashSet out = new LongOpenHashSet(CHUNKS_PER_PLAYER);
        while (playerChunkKeys.hasNext()) {
            long key = playerChunkKeys.nextLong();
            int cx = ChunkPos.getX(key);
            int cz = ChunkPos.getZ(key);
            for (int dx = -RADIUS; dx <= RADIUS; dx++) {
                for (int dz = -RADIUS; dz <= RADIUS; dz++) {
                    out.add(ChunkPos.pack(cx + dx, cz + dz));
                }
            }
        }
        return out;
    }

    /** Per-island memo of pure candidate geometry (keyed by first-occurrence center order). */
    public static final class Memo {
        // Caps retained table to at most 16,385 longs plus 128 center keys.
        private static final int MAX_TABLE_SLOTS = 1 << 14;
        private static final int MAX_RETAINED_CANDIDATES =
                HashCommon.maxFill(MAX_TABLE_SLOTS, Hash.DEFAULT_LOAD_FACTOR);
        private static final int MAX_RETAINED_CENTERS = 128;
        private static final int MAX_RETAINED_CELLS = 4_096;
        private long[] playerChunks = LongArrays.EMPTY_ARRAY;
        private Sequence sequence = Sequence.EMPTY;
        private OwnedCells ownedCells = OwnedCells.EMPTY;

        public Sequence expand(LongList orderedPlayerChunks) {
            orderedPlayerChunks = centers(orderedPlayerChunks);
            int players = orderedPlayerChunks.size();
            if (players == playerChunks.length && samePlayers(orderedPlayerChunks, players)) {
                return sequence;
            }

            Sequence next = players == 0 ? Sequence.EMPTY
                    : new Sequence(candidates(orderedPlayerChunks.iterator()));
            if (players <= MAX_RETAINED_CENTERS && next.size() <= MAX_RETAINED_CANDIDATES) {
                playerChunks = players == 0 ? LongArrays.EMPTY_ARRAY : orderedPlayerChunks.toLongArray();
                sequence = next;
            } else {
                playerChunks = LongArrays.EMPTY_ARRAY;
                sequence = Sequence.EMPTY;
            }
            return next;
        }

        private boolean samePlayers(LongList ordered, int size) {
            for (int i = 0; i < size; i++) {
                if (ordered.getLong(i) != playerChunks[i]) return false;
            }
            return true;
        }

        /**
         * Preserves core-then-halo encounter order; compares exact filtered sequence since healing skips topology
         * publish.
         */
        public OwnedCells resolveCells(LongIterator cells, int capacity, LongPredicate owner) {
            OwnedCells prior = ownedCells;
            LongList previous = prior.ordered();
            int previousSize = previous.size();
            int accepted = 0;
            LongArrayList changed = null;
            while (cells.hasNext()) {
                long cell = cells.nextLong();
                if (!owner.test(cell)) continue;
                if (changed == null && (accepted == previousSize || previous.getLong(accepted) != cell)) {
                    changed = new LongArrayList(capacity);
                    if (accepted != 0) changed.addAll(previous.subList(0, accepted));
                }
                if (changed != null) changed.add(cell);
                accepted++;
            }
            if (changed == null && accepted == previousSize) return prior;

            OwnedCells next = accepted == 0 ? OwnedCells.EMPTY : new OwnedCells(
                    new LongImmutableList(changed != null ? changed : previous.subList(0, accepted)));
            ownedCells = accepted <= MAX_RETAINED_CELLS ? next : OwnedCells.EMPTY;
            return next;
        }
    }

    /** Immutable candidate set preserving fastutil encounter order without copying. */
    public static final class Sequence {
        private static final Sequence EMPTY = new Sequence(new LongOpenHashSet(0));
        private final LongOpenHashSet chunks;

        private Sequence(LongOpenHashSet chunks) {
            this.chunks = chunks;
        }

        public int size() {
            return chunks.size();
        }

        public LongIterator iterator() {
            return LongIterators.unmodifiable(chunks.iterator());
        }
    }

    /** Immutable pass-entry ownership cut for census, candidates, and random ticks. */
    public static final class OwnedCells {
        private static final OwnedCells EMPTY = new OwnedCells(LongImmutableList.of());
        private final LongImmutableList ordered;
        private final LongOpenHashSet membership;

        private OwnedCells(LongImmutableList ordered) {
            this.ordered = ordered;
            this.membership = new LongOpenHashSet(ordered);
        }

        public LongList ordered() {
            return ordered;
        }

        public boolean contains(long cell) {
            return membership.contains(cell);
        }
    }
}
