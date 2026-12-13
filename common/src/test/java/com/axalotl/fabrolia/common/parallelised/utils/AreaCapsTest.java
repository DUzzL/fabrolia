package com.axalotl.fabrolia.common.parallelised.utils;

import org.junit.jupiter.api.Test;

import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AreaCapsTest {
    private static final int NONE = -1;
    private static final int MONSTER = 0;
    private static final int CREATURE = 1;
    private static final int CATEGORIES = 2;

    @Test
    void inclusiveSquaresApplyTheMostRestrictiveCapOnlyInTheirOverlap() {
        var caps = new AreaCaps<Object, Object>(CATEGORIES);
        var west = new Object();
        var east = new Object();
        var distant = new Object();
        long westOnly = packed(-4, -3);
        long shared = packed(-2, -3);
        long eastOnly = packed(0, -3);
        long far = packed(3, 3);
        caps.radius(1);
        caps.join(west, packed(-3, -2), false);
        caps.join(east, packed(-1, -2), false);
        caps.join(distant, far, false);
        track(caps, westOnly, MONSTER);
        track(caps, shared, MONSTER);
        track(caps, far, MONSTER);
        track(caps, shared, CREATURE);
        track(caps, eastOnly, CREATURE);

        assertEquals(2, caps.count(west, MONSTER));
        assertEquals(1, caps.count(east, MONSTER));
        assertEquals(1, caps.count(distant, MONSTER));
        assertEquals(1, caps.count(west, CREATURE));
        assertEquals(2, caps.count(east, CREATURE));
        assertTrue(caps.full(shared, MONSTER, 2));
        assertTrue(caps.full(shared, CREATURE, 2));
        assertFalse(caps.full(shared, MONSTER, 3));
        assertFalse(caps.full(eastOnly, MONSTER, 2));
        assertFalse(caps.full(westOnly, CREATURE, 2));
        assertFalse(caps.full(far, MONSTER, 2));
        assertFalse(caps.full(packed(-2, -4), MONSTER, 2));

        assertFalse(caps.reserve(new Object(), shared, MONSTER, 2));
        assertFalse(caps.reserve(new Object(), shared, CREATURE, 2));
        assertEquals(1, caps.count(east, MONSTER));
        assertEquals(1, caps.count(west, CREATURE));
    }

    @Test
    void leavingAndMovingAnOldPlayerDoesNotAffectTheirSameIdReplacement() {
        var caps = new AreaCaps<Id, Object>(CATEGORIES);
        var previous = new Id(7);
        var replacement = new Id(7);
        long previousCenter = packed(-8, 2);
        long replacementCenter = packed(4, -5);
        caps.radius(0);
        track(caps, previousCenter, MONSTER);
        track(caps, replacementCenter, MONSTER);
        track(caps, replacementCenter, MONSTER);

        caps.join(previous, previousCenter, false);
        caps.join(replacement, replacementCenter, false);
        assertEquals(1, caps.count(previous, MONSTER));
        assertEquals(2, caps.count(replacement, MONSTER));

        caps.leave(previous);
        caps.move(previous, previousCenter, false);
        assertEquals(0, caps.count(previous, MONSTER));
        assertFalse(caps.full(previousCenter, MONSTER, 1));
        assertTrue(caps.full(replacementCenter, MONSTER, 2));
        assertEquals(2, caps.count(replacement, MONSTER));
    }

    @Test
    void equalEntitiesDoNotReleaseOrConvertEachOthersReservations() {
        var caps = new AreaCaps<Object, Id>(CATEGORIES);
        var player = new Object();
        var reserved = new Id(9);
        var equal = new Id(9);
        long center = packed(-4, 1);
        caps.radius(0);
        caps.join(player, center, false);

        assertTrue(caps.reserve(reserved, center, MONSTER, 2));
        caps.release(equal);
        assertEquals(1, caps.count(player, MONSTER));
        caps.change(equal, 0L, NONE, center, MONSTER);
        assertEquals(2, caps.count(player, MONSTER));
        caps.release(reserved);
        assertEquals(1, caps.count(player, MONSTER));
        caps.change(equal, center, MONSTER, 0L, NONE);
        assertEquals(0, caps.count(player, MONSTER));
    }

    @Test
    void pendingReservationsFollowMembershipAndRadiusChanges() {
        var caps = new AreaCaps<Object, Object>(CATEGORIES);
        var first = new Object();
        var mover = new Object();
        var lateJoiner = new Object();
        var mob = new Object();
        long reservedChunk = packed(-3, 4);
        long border = packed(-2, 3);
        long outside = packed(-1, 4);
        caps.radius(1);
        caps.join(first, reservedChunk, false);
        caps.join(mover, outside, false);
        assertTrue(caps.reserve(mob, reservedChunk, MONSTER, 1));
        assertEquals(1, caps.count(first, MONSTER));
        assertEquals(0, caps.count(mover, MONSTER));

        caps.move(first, border, false);
        caps.move(mover, border, false);
        caps.join(lateJoiner, border, false);
        assertEquals(1, caps.count(first, MONSTER));
        assertEquals(1, caps.count(mover, MONSTER));
        assertEquals(1, caps.count(lateJoiner, MONSTER));

        caps.move(first, border, true);
        assertEquals(0, caps.count(first, MONSTER));
        caps.radius(0);
        assertEquals(0, caps.count(mover, MONSTER));
        assertEquals(0, caps.count(lateJoiner, MONSTER));
        caps.radius(1);
        assertEquals(1, caps.count(mover, MONSTER));
        assertEquals(1, caps.count(lateJoiner, MONSTER));
        assertEquals(0, caps.count(first, MONSTER));

        caps.leave(mover);
        caps.release(mob);
        caps.move(first, border, false);
        assertEquals(0, caps.count(mover, MONSTER));
        assertEquals(0, caps.count(lateJoiner, MONSTER));
        assertEquals(0, caps.count(first, MONSTER));
        assertFalse(caps.full(reservedChunk, MONSTER, 1));
    }

    @Test
    void conversionTransferAndRollbackConserveTheBookedSlot() {
        var caps = new AreaCaps<Object, Object>(CATEGORIES);
        var from = new Object();
        var to = new Object();
        var mob = new Object();
        var rejected = new Object();
        long source = packed(-1, 4);
        long destination = packed(4, -2);
        caps.radius(0);
        caps.join(from, source, false);
        caps.join(to, destination, false);

        assertTrue(caps.reserve(mob, source, MONSTER, 1));
        assertFalse(caps.reserve(rejected, source, MONSTER, 1));
        caps.release(rejected);
        assertTrue(caps.full(source, MONSTER, 1));
        caps.change(mob, 0L, NONE, source, MONSTER);
        assertEquals(1, caps.count(from, MONSTER));
        caps.release(mob);
        assertEquals(1, caps.count(from, MONSTER));

        caps.change(mob, source, MONSTER, destination, CREATURE);
        assertEquals(0, caps.count(from, MONSTER));
        assertEquals(1, caps.count(to, CREATURE));
        caps.change(mob, destination, CREATURE, 0L, NONE);
        assertEquals(0, caps.count(to, CREATURE));

        assertTrue(caps.reserve(rejected, source, MONSTER, 1));
        caps.release(rejected);
        caps.release(rejected);
        assertEquals(0, caps.count(from, MONSTER));
        assertTrue(caps.reserve(mob, source, MONSTER, 1));
        caps.change(mob, 0L, NONE, destination, CREATURE);
        caps.release(mob);
        assertEquals(0, caps.count(from, MONSTER));
        assertEquals(1, caps.count(to, CREATURE));
    }

    @Test
    void exactlyOneContenderBooksTheLastSlotAcrossDifferentChunks() throws Exception {
        var caps = new AreaCaps<Object, Object>(CATEGORIES);
        var player = new Object();
        var first = new Object();
        var second = new Object();
        long center = packed(0, 0);
        caps.radius(1);
        caps.join(player, center, false);
        track(caps, center, MONSTER);
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        var firstAttempt = new FutureTask<>(() -> contend(caps, first, packed(-1, 1), ready, start));
        var secondAttempt = new FutureTask<>(() -> contend(caps, second, packed(1, -1), ready, start));

        try {
            var threads = Thread.ofPlatform().daemon();
            threads.start(firstAttempt);
            threads.start(secondAttempt);
            assertTrue(ready.await(5, SECONDS), "both contenders must be ready");
            start.countDown();
            boolean firstWon = firstAttempt.get(5, SECONDS);
            boolean secondWon = secondAttempt.get(5, SECONDS);
            assertTrue(firstWon != secondWon, "exactly one contender must get the last slot");
            assertEquals(2, caps.count(player, MONSTER));
            caps.release(firstWon ? second : first);
            assertEquals(2, caps.count(player, MONSTER));
            caps.release(firstWon ? first : second);
            assertEquals(1, caps.count(player, MONSTER));
        } finally {
            start.countDown();
            firstAttempt.cancel(true);
            secondAttempt.cancel(true);
        }
    }

    @Test
    void seededTransitionsMatchABruteForceSpatialScan() {
        var caps = new AreaCaps<Object, Object>(CATEGORIES);
        var random = new Random(0x5EED);
        var players = identities(4);
        var entities = identities(8);
        var members = new Membership[players.length];
        var occupants = new Occupancy[entities.length];
        int width = 5;
        var chunks = new Chunk[width * width];
        for (int i = 0; i < chunks.length; i++) {
            chunks[i] = new Chunk(i / width - 2, i % width - 3);
        }
        int radius = 1;
        caps.radius(radius);

        for (int step = 0; step < 500; step++) {
            int p = random.nextInt(players.length);
            int e = random.nextInt(entities.length);
            var chunk = chunks[random.nextInt(chunks.length)];
            int category = random.nextInt(CATEGORIES);
            boolean spectator = random.nextInt(4) == 0;
            var before = occupants[e];
            boolean tracked = before != null && !before.reserved();
            int action = random.nextInt(8);
            String context = "step " + step + ", action " + action;

            switch (action) {
                case 0 -> {
                    if (members[p] == null) {
                        caps.join(players[p], chunk.packed(), spectator);
                        members[p] = new Membership(chunk, spectator);
                    }
                }
                case 1 -> {
                    caps.move(players[p], chunk.packed(), spectator);
                    if (members[p] != null) {
                        members[p] = new Membership(chunk, spectator);
                    }
                }
                case 2 -> {
                    caps.leave(players[p]);
                    members[p] = null;
                }
                case 3 -> {
                    radius = random.nextInt(3);
                    caps.radius(radius);
                }
                case 4 -> {
                    if (before == null) {
                        int cap = 1 + random.nextInt(3);
                        boolean allowed = largestCount(members, occupants, chunk, category, radius) < cap;
                        assertEquals(allowed, caps.reserve(entities[e], chunk.packed(), category, cap), context);
                        if (allowed) {
                            occupants[e] = new Occupancy(chunk, category, true);
                        }
                    }
                }
                case 5 -> {
                    caps.release(entities[e]);
                    if (before != null && before.reserved()) {
                        occupants[e] = null;
                    }
                }
                case 6 -> {
                    caps.change(entities[e], tracked ? before.chunk().packed() : 0L,
                            tracked ? before.category() : NONE, chunk.packed(), category);
                    occupants[e] = new Occupancy(chunk, category, false);
                }
                case 7 -> {
                    if (tracked) {
                        caps.change(entities[e], before.chunk().packed(), before.category(), 0L, NONE);
                        occupants[e] = null;
                    }
                }
            }

            for (int player = 0; player < players.length; player++) {
                for (int c = 0; c < CATEGORIES; c++) {
                    assertEquals(scan(members[player], occupants, c, radius), caps.count(players[player], c), context);
                }
            }
            for (var query : chunks) {
                for (int c = 0; c < CATEGORIES; c++) {
                    int max = largestCount(members, occupants, query, c, radius);
                    if (max > 0) {
                        assertTrue(caps.full(query.packed(), c, max), context);
                    }
                    assertFalse(caps.full(query.packed(), c, max + 1), context);
                }
            }
        }
    }

    private static boolean contend(AreaCaps<Object, Object> caps, Object mob, long chunk,
                                   CountDownLatch ready, CountDownLatch start) throws InterruptedException {
        ready.countDown();
        assertTrue(start.await(5, SECONDS), "start latch must open");
        return caps.reserve(mob, chunk, MONSTER, 2);
    }

    private static void track(AreaCaps<?, Object> caps, long chunk, int category) {
        caps.change(new Object(), 0L, NONE, chunk, category);
    }

    private static long packed(int x, int z) {
        return Integer.toUnsignedLong(x) | ((long) z << 32);
    }

    private static Object[] identities(int count) {
        var ids = new Object[count];
        for (int i = 0; i < ids.length; i++) {
            ids[i] = new Object();
        }
        return ids;
    }

    private static int scan(Membership member, Occupancy[] occupants, int category, int radius) {
        if (member == null || member.spectator()) {
            return 0;
        }
        int count = 0;
        for (var occupant : occupants) {
            if (occupant != null && occupant.category() == category && member.covers(occupant.chunk(), radius)) {
                count++;
            }
        }
        return count;
    }

    private static int largestCount(Membership[] members, Occupancy[] occupants, Chunk query, int category, int radius) {
        int largest = 0;
        for (var member : members) {
            if (member != null && member.covers(query, radius)) {
                largest = Math.max(largest, scan(member, occupants, category, radius));
            }
        }
        return largest;
    }

    private record Id(int value) {}

    private record Chunk(int x, int z) {
        long packed() {
            return AreaCapsTest.packed(x, z);
        }
    }

    private record Membership(Chunk center, boolean spectator) {
        boolean covers(Chunk target, int radius) {
            return !spectator && Math.abs(center.x() - target.x()) <= radius
                    && Math.abs(center.z() - target.z()) <= radius;
        }
    }

    private record Occupancy(Chunk chunk, int category, boolean reserved) {}
}
