package com.axalotl.fabrolia.common.regions;

import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.Arrays;

/** Only physical contact joins groups. A single large component can still have independent fronts. */
final class MobContacts {
    private static final int GROUP_LIMIT = 64;
    private static final int WORDS = MobBatch.WAVE / Long.SIZE;
    private static final double PUSH = 0.05000000074505806;
    private static final Runnable[] NO_IMPULSES = new Runnable[0];
    private final int[] heads = new int[MobBatch.WAVE * 2];
    private final int[] candidates = new int[MobBatch.WAVE];
    private final Contact[] rows = new Contact[MobBatch.WAVE];
    private final int[] parent = new int[MobBatch.WAVE];
    private final int[] order = new int[MobBatch.WAVE];
    private final int[] end = new int[MobBatch.WAVE];
    private final long[] unfinished = new long[WORDS];
    private int splitAt;

    static final class Contact {
        private double x, z, bottom, top, radius, travel;
        private int rank, next, incoming, cellX, cellZ;
        private final long[] before = new long[WORDS];
        private boolean blocked, held;
        private Runnable[] impulses = NO_IMPULSES;

        void include(AABB box, Vec3 velocity, double speed, double reach) {
            if (radius == 0) {
                x = (box.minX + box.maxX) * .5;
                z = (box.minZ + box.maxZ) * .5;
                bottom = box.minY;
                top = box.maxY;
            }
            // A vehicle, its riders and any dragon parts take one turn.
            double extent = Math.max(Math.max(x - box.minX, box.maxX - x), Math.max(z - box.minZ, box.maxZ - z));
            radius = Math.max(radius, extent + reach + 1e-7);
            bottom = Math.min(bottom, box.minY + Math.min(0, velocity.y) - 1);
            top = Math.max(top, box.maxY + Math.max(0, velocity.y) + 1);
            double drive = Math.max(.04, speed * Math.min(1, speed + .001) + .001);
            travel = Math.max(travel, Math.max(Math.abs(velocity.x), Math.abs(velocity.z)) + drive);
        }

        private boolean meets(Contact other) {
            return other.radius != 0 && other.bottom < top && other.top > bottom
                    && Math.max(Math.abs(x - other.x), Math.abs(z - other.z)) <= radius + other.radius;
        }

        boolean follows(Contact source) {
            return (before[source.rank >>> 6] & (1L << source.rank)) != 0;
        }

        private boolean ready(long[] unfinished) {
            if (held) return false;
            for (int word = rank >>> 6; word >= 0; word--) {
                if ((before[word] & unfinished[word]) != 0) return false;
            }
            return true;
        }

        // One slot per earlier contact. Its rank in the bit set is independent of completion order.
        void receive(Contact source, Runnable push) {
            if (!follows(source)) return;
            int word = source.rank >>> 6;
            int slot = Long.bitCount(before[word] & ((1L << source.rank) - 1));
            for (int i = 0; i < word; i++) slot += Long.bitCount(before[i]);
            Runnable prior = impulses[slot];
            impulses[slot] = prior == null ? push : () -> { prior.run(); push.run(); };
        }

        void apply() {
            for (int i = 0; i < incoming; i++) if (impulses[i] != null) impulses[i].run();
        }

        boolean blocked() { return blocked; }

        /** Leaves this turn, and with it its later contacts, to the ordered finish. */
        void hold() { blocked = held = true; }

        void clear() {
            if (incoming != 0) {
                Arrays.fill(impulses, 0, incoming, null);
                Arrays.fill(before, 0L);
                incoming = 0;
            }
            blocked = held = false;
            radius = travel = 0;
        }
    }

    private int bucket(int x, int z) {
        int hash = x * 0x9e3779b9 + z * 0x1b873593;
        return (hash ^ hash >>> 16) & (heads.length - 1);
    }

    private int root(int rank) {
        while (parent[rank] != rank) {
            parent[rank] = parent[parent[rank]];
            rank = parent[rank];
        }
        return rank;
    }

    void plan(MobTurn[] turns, int size) {
        Arrays.fill(heads, -1);
        int wide = -1;
        for (int i = 0; i < size; i++) {
            Contact row = rows[i] = turns[i].contact;
            parent[i] = row.rank = i;
            if (row.radius == 0) continue;
            int x = row.cellX = (int) Math.floor(row.x) >> 2;
            int z = row.cellZ = (int) Math.floor(row.z) >> 2;
            int n = 0;
            // Two sweeps of radius <= 2 meet only in the same or adjacent four-block cells.
            for (int a = x - 1; a <= x + 1; a++) {
                for (int b = z - 1; b <= z + 1; b++) {
                    for (int j = heads[bucket(a, b)]; j >= 0; j = rows[j].next) {
                        Contact peer = rows[j];
                        if (peer.cellX == a && peer.cellZ == b) candidates[n++] = j;
                    }
                }
            }
            for (int j = wide; j >= 0; j = rows[j].next) candidates[n++] = j;
            // An earlier sweep that reaches the starting box can extend this turn's reach again.
            boolean large = row.radius + row.travel > 2;
            int end = large ? i : n;
            for (int k = 0; k < end; k++) {
                Contact peer = rows[large ? k : candidates[k]];
                if (row.meets(peer)) row.travel += PUSH;
            }
            row.radius += row.travel;
            large = row.radius > 2;
            end = large ? i : n;
            int group = i;
            for (int k = 0; k < end; k++) {
                Contact peer = rows[large ? k : candidates[k]];
                if (!row.meets(peer)) continue;
                row.before[peer.rank >>> 6] |= 1L << peer.rank;
                row.incoming++;
                int other = root(peer.rank);
                parent[Math.max(group, other)] = Math.min(group, other);
                group = Math.min(group, other);
            }
            if (row.incoming > row.impulses.length) {
                row.impulses = new Runnable[Integer.highestOneBit(row.incoming) * 2];
            }
            if (large) {
                row.next = wide;
                wide = i;
            } else {
                int slot = bucket(x, z);
                row.next = heads[slot];
                heads[slot] = i;
            }
        }
        // Reuse the cell chains for a stable grouping. A group's root is its first list rank.
        Arrays.fill(heads, 0, size, -1);
        int[] sizes = candidates;
        Arrays.fill(sizes, 0, size, 0);
        for (int i = size - 1; i >= 0; i--) {
            int group = parent[i] = root(i);
            sizes[group]++;
            rows[i].next = heads[group];
            heads[group] = i;
        }
        int at = 0;
        for (int group = 0; group < size; group++) {
            if (sizes[group] == 0 || sizes[group] > GROUP_LIMIT) continue;
            int start = at;
            for (int i = heads[group]; i >= 0; i = rows[i].next) order[at++] = i;
            Arrays.fill(end, start, at, at);
        }
        splitAt = at;
        if (at == size) return;
        Arrays.fill(unfinished, 0L);
        for (int i = 0; i < size; i++) {
            if (sizes[parent[i]] <= GROUP_LIMIT) continue;
            order[at++] = i;
            rows[i].blocked = true;
            unfinished[i >>> 6] |= 1L << i;
        }
    }

    int rank(int index) { return order[index]; }

    /** Under the batch monitor. An unclaimed member behind a gate stays blocked for the owner. */
    int claim(int start, int size) {
        if (start < splitAt) return start;
        for (int i = start; i < size; i++) {
            Contact row = rows[order[i]];
            if (row.blocked && row.ready(unfinished)) {
                row.blocked = false;
                return i;
            }
        }
        return -1;
    }

    int sliceEnd(int start) {
        if (start >= splitAt) return start + 1;
        int to = end[start];
        while (to < splitAt && end[to] - start <= 8) to = end[to];
        return to;
    }

    int unclaimed(int start, int size) {
        if (start >= splitAt) while (start < size && !blocked(start)) start++;
        return start;
    }

    boolean split(int index) { return index >= splitAt; }

    void completed(int rank) {
        unfinished[rank >>> 6] &= ~(1L << rank);
    }

    boolean blocked(int index) { return rows[order[index]].blocked; }

    /** Holds only the downstream contacts, not earlier or independent branches of the group. */
    void holdFollowers(int index) {
        if (split(index)) return;
        Contact source = rows[order[index]];
        for (int j = index + 1; j < end[index]; j++) {
            Contact target = rows[order[j]];
            if (target.follows(source)) target.blocked = true;
        }
    }
}
