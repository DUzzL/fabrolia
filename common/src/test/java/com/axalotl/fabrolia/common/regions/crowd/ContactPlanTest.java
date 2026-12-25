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
    void writersOfOnePartnerFollowListOrderAroundItsOwnTurn() {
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
                    if (targets[i] == targets[j] || targets[i] == j || targets[j] == i || inRange(x, z, i, j, 4)) {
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
    void aRemoteWriterDoesNotWaitForBystandersOfItsPartner() {
        var plan = new ContactPlan();
        plan.reset(64);
        // 1 and 3 stand beside the target 4 without writing to it.
        double[] x = {50, 3, 100, 2, 0, 150, -2};
        for (int i = 0; i < 64; i++) plan.nodeAt(i, i < x.length ? x[i] : i * 80, 0);
        plan.partner(0, 4);
        plan.partner(2, 4);
        plan.partner(5, 4);
        plan.seal();
        assertEquals(0, plan.pending(1));
        assertEquals(1, plan.pending(2), "the previous writer of the same target");
        assertEquals(1, plan.pending(3), "only its neighbour 1");
        assertEquals(2, plan.pending(4), "its neighbour 3, which follows 1, and its last earlier writer");
        assertEquals(1, plan.pending(5));
        assertEquals(4, plan.criticalPathLength());
    }

    @Test
    void aHubOrdersEverythingInItsRadiusAndNothingElseWithEachOther() {
        var random = new Random(5501);
        var plan = new ContactPlan();
        for (int round = 0; round < 40; round++) {
            int n = 64 + random.nextInt(200);
            double spread = round % 2 == 0 ? 60 : 6000;
            double[] x = new double[n], z = new double[n];
            plan.reset(n);
            for (int i = 0; i < n; i++) {
                x[i] = random.nextDouble() * spread - spread / 2;
                z[i] = random.nextDouble() * spread - spread / 2;
                plan.nodeAt(i, x[i], z[i]);
            }
            int first = random.nextInt(n), second = random.nextInt(n);
            double radius = 4 + random.nextDouble() * 9;
            plan.hub(first, radius);
            plan.hub(second, radius);
            plan.seal();
            BitSet[] reachable = new BitSet[n];
            for (int i = n - 1; i >= 0; i--) {
                reachable[i] = new BitSet(n);
                for (int edge = plan.edgeEnd(i) - 1; edge >= plan.edgeStart(i); edge--) {
                    int to = plan.successor(edge);
                    reachable[i].set(to);
                    reachable[i].or(reachable[to]);
                    assertTrue(inRange(x, z, i, to, 4) || i == first || i == second || to == first || to == second);
                }
                for (int j = i + 1; j < n; j++) {
                    boolean related = (i == first || i == second || j == first || j == second) && inRange(x, z, i, j, radius);
                    if (related) assertTrue(reachable[i].get(j), "unordered with a hub: " + i + " and " + j);
                }
            }
        }
    }

    @Test
    void resourcesAndLinksOrderEveryCompetitorAndNobodyElse() {
        var random = new Random(90125);
        var plan = new ContactPlan();
        for (int round = 0; round < 40; round++) {
            int n = 64 + random.nextInt(200);
            double spread = round % 2 == 0 ? 40 : 4000; // Direct cell indexing, then hashing.
            double[] x = new double[n], z = new double[n];
            plan.reset(n);
            for (int i = 0; i < n; i++) {
                x[i] = random.nextDouble() * spread - spread / 2;
                z[i] = random.nextDouble() * spread - spread / 2;
                plan.nodeAt(i, x[i], z[i]);
            }
            int items = random.nextInt(20);
            double[] itemX = new double[items], itemZ = new double[items], radius = new double[items];
            for (int r = 0; r < items; r++) {
                int near = random.nextInt(n);
                itemX[r] = x[near] + random.nextDouble() * 6 - 3;
                itemZ[r] = z[near] + random.nextDouble() * 6 - 3;
                radius[r] = random.nextDouble() * 5;
                plan.resource(itemX[r], itemZ[r], radius[r]);
            }
            int a = random.nextInt(n), b = (a + 1 + random.nextInt(n - 1)) % n;
            plan.link(a, b);
            plan.seal();

            BitSet[] expected = new BitSet[n], actual = new BitSet[n];
            for (int i = n - 1; i >= 0; i--) {
                expected[i] = new BitSet(n);
                actual[i] = new BitSet(n);
                for (int j = i + 1; j < n; j++) {
                    boolean related = inRange(x, z, i, j, 4) || i == Math.min(a, b) && j == Math.max(a, b);
                    for (int r = 0; r < items && !related; r++) {
                        related = Math.abs(x[i] - itemX[r]) <= radius[r] && Math.abs(z[i] - itemZ[r]) <= radius[r]
                                && Math.abs(x[j] - itemX[r]) <= radius[r] && Math.abs(z[j] - itemZ[r]) <= radius[r];
                    }
                    if (!related) continue;
                    expected[i].set(j);
                    expected[i].or(expected[j]);
                }
                for (int edge = plan.edgeEnd(i) - 1; edge >= plan.edgeStart(i); edge--) {
                    actual[i].set(plan.successor(edge));
                    actual[i].or(actual[plan.successor(edge)]);
                }
                BitSet missing = (BitSet) expected[i].clone();
                missing.andNot(actual[i]);
                assertTrue(missing.isEmpty(), "unordered competitors of " + i + ": " + missing);
            }
        }
        plan.reset(64);
        for (int i = 0; i < 64; i++) plan.nodeAt(i, i * 10, 0);
        plan.resource(5, 0, 5);
        plan.resource(1e12, -1e12, 5);
        plan.seal();
        assertEquals(1, plan.edgeCount(), "only the two bodies beside the item");
        assertEquals(1, plan.pending(1));
    }

    @Test
    void aTargetSharedByTheWholeCrowdIsOneChain() {
        for (int target : new int[]{0, 100, 255}) {
            var plan = new ContactPlan();
            plan.reset(256);
            for (int i = 0; i < 256; i++) plan.nodeAt(i, 10 * i, 0);
            for (int i = 0; i < 256; i++) if (i != target) plan.partner(i, target);
            plan.seal();
            assertEquals(256, plan.criticalPathLength());
            assertEquals(255, plan.edgeCount());
        }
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
        for (int node = 1; node <= 17; node++) plan.nodeAt(node, 5.75, 0.0);
        plan.nodeAt(18, 4.25, 0.0);
        for (int node = 19; node < 64; node++) plan.nodeAt(node, 8.0 * node, 0.0);
        plan.seal();

        // Sixteen misses are skipped; the next entry retains a chain to the real contact at node 18.
        assertEquals(17, plan.successor(plan.edgeEnd(0) - 1));
        assertEquals(18, plan.successor(plan.edgeEnd(17) - 1));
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
