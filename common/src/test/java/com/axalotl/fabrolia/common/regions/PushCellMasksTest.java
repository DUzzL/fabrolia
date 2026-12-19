package com.axalotl.fabrolia.common.regions;

import net.minecraft.world.phys.AABB;
import org.junit.jupiter.api.Test;

import java.util.Random;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PushCellMasksTest {
    @Test
    void joinedPagesPruneOnEveryAxisAndPreserveSnapshotOrdinals() throws Exception {
        AABB near = new AABB(1, 1, 1, 2, 2, 2);
        AABB[] far = {
                new AABB(13, 1, 1, 14, 2, 2),
                new AABB(1, 13, 1, 2, 14, 2),
                new AABB(1, 1, 13, 2, 2, 14)
        };
        AABB[] boxes = new AABB[135];
        for (int i = 0; i < boxes.length; i++) boxes[i] = far[i % far.length];
        for (int i : new int[]{0, 2, 63, 64, 72, 127, 134}) boxes[i] = near;

        var masks = new PushCellMasks(boxes.length, near);
        assertEquals(3, masks.words());
        var helper = Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().factory());
        try {
            var tail = helper.submit(() -> masks.build(boxes, 1, masks.words()));
            masks.build(boxes, 0, 1);
            tail.get(5, TimeUnit.SECONDS);
        } finally {
            helper.shutdownNow();
        }

        assertTrue(masks.useful());
        long query = masks.projection(near);
        assertEquals(0x8000_0000_0000_0005L, masks.candidates(0, query));
        assertEquals(0x8000_0000_0000_0101L, masks.candidates(1, query));
        assertEquals(0x40L, masks.candidates(2, query));
        assertEquals(0x7fL, masks.candidates(2, masks.projection(new AABB(0, 0, 0, 16, 16, 16))));
    }

    @Test
    void retainsVanillaIntersectionsAtCellAndSectionBoundaries() {
        AABB anchor = new AABB(-9, -9, -9, -7, -7, -7);
        for (int axis = 0; axis < 3; axis++) {
            for (double edge : new double[]{-16, -12, -8, -4, 0}) {
                AABB[] boxes = {
                        alongAxis(axis, edge - 1, edge),
                        alongAxis(axis, edge, edge + 1),
                        alongAxis(axis, Math.nextDown(edge), Math.nextUp(edge)),
                        alongAxis(axis, edge, edge)
                };
                var masks = build(anchor, boxes);
                for (AABB query : boxes) assertRetainsVanillaHits(masks, boxes, query);
            }
        }
    }

    @Test
    void retainsVanillaIntersectionsAcrossRandomizedSectionsAndQueries() {
        var random = new Random(0xfab2_640L);
        for (int trial = 0; trial < 12; trial++) {
            int x = random.nextInt(-30_000_000, 30_000_001);
            int y = random.nextInt(-64, 321);
            int z = random.nextInt(-30_000_000, 30_000_001);
            AABB[] boxes = new AABB[193];
            for (int i = 0; i < boxes.length; i++) boxes[i] = randomBox(random, x, y, z);
            var masks = build(boxes[0], boxes);
            for (AABB query : boxes) assertRetainsVanillaHits(masks, boxes, query);
            for (int i = 0; i < 80; i++) assertRetainsVanillaHits(masks, boxes, randomBox(random, x, y, z));
        }
    }

    @Test
    void movementCanKeepOrOutgrowTheCapturedCells() {
        AABB captured = new AABB(1, 1, 1, 2, 2, 2);
        AABB sameCells = new AABB(2, 2, 2, 3, 3, 3);
        AABB[] moved = {
                new AABB(5, 1, 1, 6, 2, 2),
                new AABB(1, 5, 1, 2, 6, 2),
                new AABB(1, 1, 5, 2, 2, 6),
                new AABB(1, 1, 1, 5, 2, 2)
        };
        var masks = build(captured, captured);
        long original = masks.projection(captured);
        assertTrue(masks.covers(original, sameCells));
        assertEquals(1L, masks.candidates(0, masks.projection(sameCells)));
        for (AABB next : moved) assertFalse(masks.covers(original, next));
        assertTrue(masks.covers(masks.projection(new AABB(0, 0, 0, 16, 16, 16)), captured));
    }

    @Test
    void extremeAndNonFiniteCoordinatesRemainConservative() {
        double huge = Double.MAX_VALUE;
        double beforeHuge = Math.nextDown(huge);
        double infinity = Double.POSITIVE_INFINITY;
        double nan = Double.NaN;
        AABB[] boxes = {
                new AABB(beforeHuge, beforeHuge, beforeHuge, huge, huge, huge),
                new AABB(-huge, -huge, -huge, -beforeHuge, -beforeHuge, -beforeHuge),
                new AABB(-infinity, -infinity, -infinity, infinity, infinity, infinity),
                new AABB(-huge, -huge, -huge, huge, huge, huge),
                new AABB(nan, nan, nan, nan, nan, nan),
                new AABB(-1, -1, -1, 1, 1, 1)
        };
        for (AABB anchor : boxes) {
            var masks = build(anchor, boxes);
            for (AABB query : boxes) assertRetainsVanillaHits(masks, boxes, query);
            assertEquals(0x3fL, masks.candidates(0, masks.projection(boxes[4])));
        }
    }

    @Test
    void cannotPruneAnAabbWithCustomIntersectionSemantics() {
        AABB query = new AABB(1, 1, 1, 2, 2, 2);
        AABB custom = new AABB(13, 13, 13, 14, 14, 14) {
            @Override
            public boolean intersects(AABB other) {
                return true;
            }
        };
        var masks = build(query, custom);
        assertEquals(1L, masks.candidates(0, masks.projection(query)));
        assertFalse(masks.covers(masks.projection(query), custom));
    }

    @Test
    void aPileOf3500OverlappingBoxesFallsBackWithoutLosingCandidates() {
        AABB[] boxes = new AABB[3500];
        for (int i = 0; i < boxes.length; i++) {
            double spread = (i & 7) * 0.125;
            boxes[i] = new AABB(3.75 - spread, 7.75 - spread, 11.75 - spread,
                    3.875 + spread, 7.875 + spread, 11.875 + spread);
        }
        var masks = build(boxes[0], boxes);
        assertFalse(masks.useful());

        long candidates = 0;
        for (AABB box : boxes) {
            long query = masks.projection(box);
            for (int word = 0; word < masks.words(); word++) {
                candidates += Long.bitCount(masks.candidates(word, query));
            }
        }
        assertEquals(12_246_500L, candidates - boxes.length);
    }

    private static PushCellMasks build(AABB anchor, AABB... boxes) {
        var masks = new PushCellMasks(boxes.length, anchor);
        masks.build(boxes, 0, masks.words());
        return masks;
    }

    private static void assertRetainsVanillaHits(PushCellMasks masks, AABB[] boxes, AABB query) {
        long projection = masks.projection(query);
        for (int word = 0; word < masks.words(); word++) {
            int first = word * Long.SIZE;
            long expected = 0;
            for (int i = first; i < Math.min(first + Long.SIZE, boxes.length); i++) {
                if (boxes[i].intersects(query)) expected |= 1L << (i - first);
            }
            long candidates = masks.candidates(word, projection);
            assertEquals(expected, expected & candidates, () -> "lost intersections for " + query + " at ordinal " + first);
        }
    }

    private static AABB alongAxis(int axis, double min, double max) {
        return switch (axis) {
            case 0 -> new AABB(min, -9, -9, max, -7, -7);
            case 1 -> new AABB(-9, min, -9, -7, max, -7);
            default -> new AABB(-9, -9, min, -7, -7, max);
        };
    }

    private static AABB randomBox(Random random, int x, int y, int z) {
        double minX = x + random.nextDouble(-24, 24);
        double minY = y + random.nextDouble(-24, 24);
        double minZ = z + random.nextDouble(-24, 24);
        double extent = random.nextInt(5) == 0 ? 16 : 2;
        return new AABB(minX, minY, minZ, minX + random.nextDouble(extent),
                minY + random.nextDouble(extent), minZ + random.nextDouble(extent));
    }
}
