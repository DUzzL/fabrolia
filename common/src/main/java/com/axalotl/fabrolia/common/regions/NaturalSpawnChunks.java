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
 * Vanilla's natural-spawn chunk set, expressed per lane.
 *
 * <p>{@code DistanceManager.naturalSpawnChunkCounter} is a
 * {@code FixedPlayerDistanceChunkTracker(8)}: a chunk is a spawn candidate
 * (and counts toward {@code getNaturalSpawnChunkCount}, the global-cap
 * denominator) iff it lies within Chebyshev distance {@link #RADIUS} of the
 * chunk of a counted player — loaded or not. Islands are separated by at
 * least two empty grid cells (16 chunks), so the squares of players on
 * different islands never overlap: the per-lane sets partition vanilla's
 * level-wide set exactly, and their sizes add up to vanilla's count.
 */
public final class NaturalSpawnChunks {

    /** {@code FixedPlayerDistanceChunkTracker(8)}: 17×17 = 289 chunks per player. */
    public static final int RADIUS = 8;
    private static final int CHUNKS_PER_PLAYER = (2 * RADIUS + 1) * (2 * RADIUS + 1);

    private NaturalSpawnChunks() {}

    /** Main needs only the denominator, not the encounter order used by the island chunk pass. */
    public static int count(LongList playerChunkKeys) {
        return switch (playerChunkKeys.size()) {
            case 0 -> 0;
            case 1 -> CHUNKS_PER_PLAYER;
            default -> candidates(centers(playerChunkKeys).iterator()).size();
        };
    }

    // Re-inserting an existing square cannot insert a new key or trigger a rehash.
    // Preserve FIRST occurrence order: iteration order of the resulting table feeds
    // the shuffle. Keep every player in the separate live eligibility / local-cap pass.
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

    /**
     * One island's last pure candidate geometry, confined to its unit claim.
     * The key preserves the order of the first insertion of each center.
     * Player positions, live ownership, chunk readiness and spawning
     * predicates are deliberately not part of this memo.
     */
    public static final class Memo {
        // The builder starts below this power of two and only inserts. At
        // maxFill it still has not grown past this table (the next add grows
        // it). The retained payload is at most 16,385 table longs plus 128
        // player keys, independently of the size of an uncached pass.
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
         * Preserve the core-then-halo encounter order of the current owner scan.
         * A live Region can be healed without a topology publication, so only
         * the exact filtered sequence proves a hit, not a topology token.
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

    /**
     * The original Fastutil table, privately owned and never mutated after
     * construction. The read-only iterator preserves its exact encounter
     * order without copying all candidates on a miss.
     */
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

    /** One immutable pass-entry ownership cut used by census, candidates and random ticks. */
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
