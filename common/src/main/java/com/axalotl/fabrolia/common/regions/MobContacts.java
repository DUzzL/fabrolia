package com.axalotl.fabrolia.common.regions;

import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.Arrays;

/** Only physical contact orders turns. The owner builds the graph in list order before dispatch. */
final class MobContacts {
    private static final double PUSH = 0.05000000074505806;
    private static final int[] NO_EDGES = new int[0];
    private static final Runnable[] NO_IMPULSES = new Runnable[0];
    private final int[] heads = new int[MobBatch.WAVE * 2];
    private final int[] candidates = new int[MobBatch.WAVE];
    private final Contact[] rows = new Contact[MobBatch.WAVE];
    private final int[] ready = new int[MobBatch.WAVE];
    private int available;

    static final class Contact {
        private double x, z, bottom, top, radius, travel;
        private int rank, next, pending, incoming, outgoing;
        private int[] earlier = NO_EDGES, later = NO_EDGES;
        private Runnable[] impulses = NO_IMPULSES;

        void include(AABB box, Vec3 velocity, double speed) {
            if (radius == 0) {
                x = (box.minX + box.maxX) * .5;
                z = (box.minZ + box.maxZ) * .5;
                bottom = box.minY;
                top = box.maxY;
            }
            // A vehicle, its riders and any dragon parts take one turn.
            double extent = Math.max(Math.max(x - box.minX, box.maxX - x), Math.max(z - box.minZ, box.maxZ - z));
            radius = Math.max(radius, extent + 1e-7);
            bottom = Math.min(bottom, box.minY + Math.min(0, velocity.y) - 1);
            top = Math.max(top, box.maxY + Math.max(0, velocity.y) + 1);
            double drive = Math.max(.04, speed * Math.min(1, speed + .001) + .001);
            travel = Math.max(travel, Math.max(Math.abs(velocity.x), Math.abs(velocity.z)) + drive);
        }

        private boolean meets(Contact other) {
            return other.radius != 0 && other.bottom < top && other.top > bottom
                    && Math.max(Math.abs(x - other.x), Math.abs(z - other.z)) <= radius + other.radius;
        }

        private void follow(Contact source) {
            if (incoming == earlier.length) {
                earlier = Arrays.copyOf(earlier, Math.max(4, incoming * 2));
                impulses = new Runnable[earlier.length];
            }
            earlier[incoming++] = source.rank;
            if (source.outgoing == source.later.length) {
                source.later = Arrays.copyOf(source.later, Math.max(4, source.outgoing * 2));
            }
            source.later[source.outgoing++] = rank;
        }

        boolean follows(Contact source) {
            return source.rank < rank && Arrays.binarySearch(earlier, 0, incoming, source.rank) >= 0;
        }

        // Each edge has one writer. Two unrelated sources can push the same later mob concurrently.
        void receive(Contact source, Runnable push) {
            if (source.rank >= rank) return;
            int slot = Arrays.binarySearch(earlier, 0, incoming, source.rank);
            if (slot < 0) return;
            Runnable prior = impulses[slot];
            impulses[slot] = prior == null ? push : () -> { prior.run(); push.run(); };
        }

        void apply() {
            for (int i = 0; i < incoming; i++) if (impulses[i] != null) impulses[i].run();
        }

        boolean blocked() { return pending != 0; }

        void clear() {
            Arrays.fill(impulses, 0, incoming, null);
            incoming = outgoing = pending = 0;
            radius = travel = 0;
        }
    }

    private int bucket(int x, int z) {
        int hash = x * 0x9e3779b9 + z * 0x1b873593;
        return (hash ^ hash >>> 16) & (heads.length - 1);
    }

    void plan(MobTurn[] turns, int size) {
        Arrays.fill(heads, -1);
        int wide = -1;
        available = 0;
        for (int i = 0; i < size; i++) {
            Contact row = rows[i] = turns[i].contact;
            row.rank = i;
            if (row.radius == 0) { // Not admitted at publication.
                ready[available++] = i;
                continue;
            }
            int x = (int) Math.floor(row.x) >> 2, z = (int) Math.floor(row.z) >> 2;
            int n = 0;
            // Two sweeps of radius <= 2 meet only in the same or adjacent four-block cells.
            for (int a = x - 1; a <= x + 1; a++) {
                for (int b = z - 1; b <= z + 1; b++) {
                    for (int j = heads[bucket(a, b)]; j >= 0; j = rows[j].next) {
                        Contact peer = rows[j];
                        if ((int) Math.floor(peer.x) >> 2 == a && (int) Math.floor(peer.z) >> 2 == b) candidates[n++] = j;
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
            for (int k = 0; k < end; k++) {
                Contact peer = rows[large ? k : candidates[k]];
                if (row.meets(peer)) row.follow(peer);
            }
            if (large) {
                row.next = wide;
                wide = i;
            } else {
                int slot = bucket(x, z);
                row.next = heads[slot];
                heads[slot] = i;
            }
            row.pending = row.incoming;
            if (row.pending == 0) ready[available++] = i;
            else Arrays.sort(row.earlier, 0, row.incoming);
        }
    }

    int available() { return available; }
    int rank(int index) { return ready[index]; }
    boolean hasFollowers(int rank) { return rows[rank].outgoing != 0; }

    /** Under the batch monitor: the last predecessor publishes all incoming pushes. */
    void completed(int rank) {
        Contact row = rows[rank];
        for (int i = 0; i < row.outgoing; i++) {
            int target = row.later[i];
            if (--rows[target].pending == 0) ready[available++] = target;
        }
    }
}
