package com.axalotl.fabrolia.common.regions.crowd;

import org.junit.jupiter.api.Test;

import java.util.BitSet;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ContactPlanTest {
    @Test
    void preservesExactlyTheReachabilityOfAllOrderedContactPairs() {
        Random random = new Random(7813);
        for (int radius = 1; radius <= 2; radius++) {
            ContactPlan plan = new ContactPlan(radius);
            for (int repeat = 0; repeat < 100; repeat++) {
                int[] x = new int[random.nextInt(128)];
                int[] z = new int[x.length];
                for (int i = 0; i < x.length; i++) {
                    x[i] = random.nextInt(13) - 6;
                    z[i] = random.nextInt(13) - 6;
                }
                assertGraph(plan, x, z, radius);
            }
            int[] extremeX = new int[64];
            int[] extremeZ = new int[64];
            extremeX[0] = Integer.MIN_VALUE;
            extremeX[1] = Integer.MAX_VALUE;
            extremeX[2] = Integer.MIN_VALUE + 1;
            extremeZ[3] = Integer.MIN_VALUE;
            extremeZ[4] = Integer.MAX_VALUE;
            assertGraph(plan, extremeX, extremeZ, radius);
        }
    }

    @Test
    void switchesBetweenDenseGridsHashingAndSmallFifoCutsAtBothCoordinateLimits() {
        ContactPlan plan = new ContactPlan();
        for (int edge : new int[]{Integer.MIN_VALUE, Integer.MAX_VALUE}) {
            for (int count : new int[]{128, 64, 63, 1, 0, 257, 7, 64}) {
                int[] x = new int[count], z = new int[count];
                int sign = edge < 0 ? 1 : -1;
                for (int i = 0; i < count; i++) {
                    x[i] = edge + sign * (i % 7);
                    z[i] = edge + sign * (i % 5);
                }
                assertGraph(plan, x, z, 2);
                if (count > 2) {
                    x[0] = ~edge;
                    z[1] = ~edge;
                    assertGraph(plan, x, z, 2);
                }
            }
        }
    }

    @Test
    void extraWritersOrderBothSidesOfEveryLocalAndRemotePartner() {
        var random = new Random(43031);
        var plan = new ContactPlan();
        for (int round = 0; round < 32; round++) {
            int n = 64 + random.nextInt(160);
            double[] x = new double[n], z = new double[n];
            int[] targets = new int[n];
            plan.reset(n);
            for (int node = 0; node < n; node++) {
                x[node] = (random.nextInt(65) - 32) * 0.5;
                z[node] = (random.nextInt(65) - 32) * 0.5;
                plan.nodeAt(node, x[node], z[node]);
            }
            for (int node = 0; node < n; node++) {
                int target = round % 3 == 0 ? 1 : random.nextInt(n);
                targets[node] = target;
                if (target != node) plan.partner(node, target);
            }
            plan.seal();

            int[] incoming = new int[n];
            BitSet[] reachable = new BitSet[n];
            for (int i = n - 1; i >= 0; i--) {
                reachable[i] = new BitSet(n);
                BitSet direct = new BitSet(n);
                int depth = 1;
                for (int edge = plan.edgeEnd(i) - 1; edge >= plan.edgeStart(i); edge--) {
                    int to = plan.successor(edge);
                    assertTrue(to > i && !direct.get(to));
                    direct.set(to);
                    incoming[to]++;
                    reachable[i].set(to);
                    reachable[i].or(reachable[to]);
                    depth = Math.max(depth, 1 + plan.reverseDepth(to));
                }
                assertEquals(depth, plan.reverseDepth(i));
                for (int j = i + 1; j < n; j++) {
                    if (targets[i] == targets[j]
                            || inRange(x, z, i, j, 4)
                            || inRange(x, z, i, targets[j], 2)
                            || inRange(x, z, j, targets[i], 2)) {
                        assertTrue(reachable[i].get(j), "unordered writers: " + i + " and " + j);
                    }
                }
            }
            for (int i = 0; i < n; i++) assertEquals(incoming[i], plan.pending(i));
        }

        // Reopening without declarations must not leave the previous writer chains attached.
        plan.reset(64);
        for (int i = 0; i < 64; i++) plan.nodeAt(i, i * 10, 0);
        plan.seal();
        assertEquals(0, plan.edgeCount());
        assertEquals(1, plan.criticalPathLength());
    }

    private static boolean inRange(double[] x, double[] z, int a, int b, double reach) {
        return Math.abs(x[a] - x[b]) <= reach && Math.abs(z[a] - z[b]) <= reach;
    }

    @Test
    void rejectedPartnerReplacementKeepsTheOriginalOrderWithoutWrappingTheGrid() {
        var plan = new ContactPlan();
        plan.reset(64);
        plan.nodeAt(0, 0, 0);
        plan.nodeAt(1, -6e9, 0);
        plan.nodeAt(2, 6e9, 0);
        for (int i = 3; i < 64; i++) plan.nodeAt(i, i * 20, 0);
        plan.partner(0, 1);
        assertThrows(IllegalStateException.class, () -> plan.partner(0, 2));
        plan.seal();
        assertEquals(1, plan.pending(1));
        assertEquals(0, plan.pending(2));
    }

    @Test
    void remoteWriterOnOneSideCannotRaceAnUnrelatedWriterOnTheOther() {
        var plan = new ContactPlan();
        plan.reset(64);
        plan.nodeAt(0, -3, 0);
        plan.nodeAt(1, 2, 0);
        plan.nodeAt(2, 0, 0);
        for (int i = 3; i < 64; i++) plan.nodeAt(i, 100 * i, 0);
        plan.partner(0, 2);
        plan.seal();
        assertEquals(1, plan.pending(1), "0 and 1 are five blocks apart, but both can change 2");
        assertEquals(3, plan.criticalPathLength());
        assertEquals(0, plan.pending(3), "unrelated work should remain independent");
    }

    @Test
    void remoteTradesOrderRealWritersButNotBystandersInFringeCells() {
        var plan = new ContactPlan();
        plan.reset(64);
        // No local writer between 0 and 2: both write 4. Body 1 occupies an adjacent
        // cell but cannot write 4. Body 3 can, and must see both previous trades.
        double[] x = {50, 3, 100, 2, 0, 150, -2};
        for (int i = 0; i < 64; i++) plan.nodeAt(i, i < x.length ? x[i] : i * 80, 0);
        plan.partner(0, 4);
        plan.partner(2, 4);
        plan.partner(5, 4);
        plan.seal();
        assertEquals(0, plan.pending(1));
        assertEquals(1, plan.pending(2));
        assertEquals(6, plan.criticalPathLength());
    }

    @Test
    void lateLocalWriterConnectsSuccessiveRemoteTradesAcrossAnInterveningLocalTurn() {
        var plan = new ContactPlan();
        plan.reset(64);
        for (int i = 0; i < 64; i++) plan.nodeAt(i, i == 1 ? 0 : i == 3 ? 1 : 500 + 20 * i, 0);
        plan.partner(0, 3);
        plan.partner(2, 3);
        plan.seal();
        assertEquals(4, plan.criticalPathLength());
        for (int i = 1; i < 4; i++) assertTrue(plan.pending(i) > 0);
    }

    @Test
    void denselySharedTargetCannotExhaustTheNormalEdgeBudget() {
        var plan = new ContactPlan();
        plan.reset(256);
        int node = 0;
        int writers = 221;
        for (; node < writers; node++) plan.nodeAt(node, 1, 1);
        for (int x = -4; x <= 4; x += 2) {
            for (int z = -4; z <= 4; z += 2) plan.nodeAt(node++, x + 1, z + 1);
        }
        int remoteStart = node;
        for (int x = -2; x <= 2; x += 2) {
            for (int z = -2; z <= 2; z += 2) plan.nodeAt(node++, x + 101, z + 101);
        }
        // Ten later targets per writer exceed the linear indexing budget. The
        // conservative graph has 25 local and 9 partner cells and must grow.
        plan.nodeAt(node++, 101, 101);
        for (int i = 0; i < writers; i++) plan.partner(i, remoteStart + 4);
        plan.seal();

        // Neither the normal chain nor the nine remote successors may be lost on growth.
        int[] visits = new int[node];
        try (var window = new CrowdWindow()) {
            window.open(plan, i -> {
                if (i > 0 && i < writers) assertEquals(1, visits[i - 1]);
                if (i >= remoteStart) assertEquals(1, visits[writers - 1]);
                visits[i]++;
            });
            window.drainAsCoordinator();
        }
        for (int count : visits) assertEquals(1, count);
    }

    @Test
    void reusesThePlanAcrossOversizedDenseAndEmptyWindows() {
        ContactPlan plan = new ContactPlan();
        int dense = 4351;
        build(plan, new int[dense], new int[dense]);
        assertEquals(dense, plan.criticalPathLength());
        assertEquals(dense - 1, plan.edgeCount());

        plan.reset(0);
        plan.seal();
        assertEquals(0, plan.criticalPathLength());
        assertEquals(0, plan.edgeCount());

        assertGraph(plan, new int[]{0}, new int[]{0}, 2);
        assertGraph(plan, new int[]{0, -4, 4}, new int[]{0, 0, 0}, 2);
    }

    @Test
    void boundsCompletionFanoutWhenOneNodeBordersALongChain() {
        int[] x = new int[128];
        x[0] = 2;
        ContactPlan plan = new ContactPlan();
        assertGraph(plan, x, new int[x.length], 2);

        assertEquals(1, plan.edgeEnd(0) - plan.edgeStart(0));
        assertEquals(1, plan.successor(plan.edgeStart(0)));
    }

    @Test
    void exactContactsIncludeTheBoundaryAndSkipAnEarlierMissInTheSameCell() {
        for (int radius = 1; radius <= 2; radius++) {
            ContactPlan plan = new ContactPlan(radius);
            double reach = radius * ContactPlan.CELL_BLOCKS;
            for (int size : new int[]{3, 64}) {
                for (boolean swapAxes : new boolean[]{false, true}) {
                    plan.reset(size);
                    addExact(plan, 0, -0.25, -0.25, swapAxes);
                    addExact(plan, 1, reach - 0.125, -0.25, swapAxes);
                    addExact(plan, 2, reach - 0.25, -0.25, swapAxes);
                    for (int node = 3; node < size; node++) plan.nodeAt(node, 8.0 * node, 8.0 * node);
                    plan.seal();

                    assertEquals(0, plan.pending(1), "the first entry in the cell is outside real reach");
                    assertEquals(2, plan.pending(2), "the boundary point follows both earlier contacts");
                    assertEquals(2, plan.successor(plan.edgeEnd(0) - 1));
                }
            }
        }
    }

    @Test
    void twoWritersOfOnePartnerStayOrderedAtARoundedCellBoundary() {
        for (int sign : new int[]{-1, 1}) {
            var plan = new ContactPlan();
            plan.reset(64);
            plan.nodeAt(0, sign * Math.nextDown(2.0), 0);
            plan.nodeAt(1, sign * 6.0, 0);
            plan.nodeAt(2, sign * 4.0, 0);
            for (int i = 3; i < 64; i++) plan.nodeAt(i, 10.0 * i, 0);
            plan.seal();
            assertEquals(1, plan.pending(1), "the second writer must wait for the first");
            assertEquals(3, plan.criticalPathLength());
        }
    }

    @Test
    void exactProbingFallsBackToTheNextUntestedNodeInTheCell() {
        ContactPlan plan = new ContactPlan();
        plan.reset(64);
        plan.nodeAt(0, 0.25, 0.0);
        for (int node = 1; node <= 5; node++) plan.nodeAt(node, 5.75, 0.0);
        plan.nodeAt(6, 4.25, 0.0);
        for (int node = 7; node < 64; node++) plan.nodeAt(node, 8.0 * node, 0.0);
        plan.seal();

        // Four misses are skipped; the fifth entry retains a chain to the real contact at node 6.
        assertEquals(5, plan.successor(plan.edgeEnd(0) - 1));
        assertEquals(6, plan.successor(plan.edgeEnd(5) - 1));
    }

    private static void addExact(ContactPlan plan, int node, double x, double z, boolean swapAxes) {
        plan.nodeAt(node, swapAxes ? z : x, swapAxes ? x : z);
    }

    private static void assertGraph(ContactPlan plan, int[] x, int[] z, int radius) {
        build(plan, x, z);
        BitSet[] expected = new BitSet[x.length];
        BitSet[] actual = new BitSet[x.length];
        BitSet direct = new BitSet(x.length);
        int[] pending = new int[x.length];
        int[] depth = new int[x.length];
        int longest = 0;
        int edges = 0;
        for (int from = x.length - 1; from >= 0; from--) {
            expected[from] = new BitSet(x.length);
            actual[from] = new BitSet(x.length);
            depth[from] = 1;
            for (int to = from + 1; to < x.length; to++) {
                if (!touch(x, z, from, to, radius)) continue;
                expected[from].set(to);
                expected[from].or(expected[to]);
                depth[from] = Math.max(depth[from], depth[to] + 1);
            }
            longest = Math.max(longest, depth[from]);

            direct.clear();
            for (int edge = plan.edgeEnd(from) - 1; edge >= plan.edgeStart(from); edge--) {
                int to = plan.successor(edge);
                assertTrue(to > from && touch(x, z, from, to, radius), "invalid contact edge");
                assertTrue(!direct.get(to), "duplicate predecessor");
                direct.set(to);
                actual[from].set(to);
                actual[from].or(actual[to]);
                pending[to]++;
                edges++;
            }
            assertEquals(expected[from], actual[from], "nodes reachable from " + from);
            if (x.length >= ContactPlan.PRIORITY_MIN_NODES) assertEquals(depth[from], plan.reverseDepth(from));
        }
        for (int node = 0; node < x.length; node++) assertEquals(pending[node], plan.pending(node));
        assertEquals(edges, plan.edgeCount());
        assertEquals(longest, plan.criticalPathLength());
    }

    static ContactPlan build(ContactPlan plan, int[] x, int[] z) {
        plan.reset(x.length);
        for (int i = 0; i < x.length; i++) plan.node(i, x[i], z[i]);
        plan.seal();
        return plan;
    }

    static boolean touch(int[] x, int[] z, int i, int j, int radius) {
        return Math.abs((long) x[i] - x[j]) <= radius && Math.abs((long) z[i] - z[j]) <= radius;
    }
}
