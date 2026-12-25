package com.axalotl.fabrolia.common.regions;

import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;

/**
 * Pure primitive-long geometry for Overworld<->Nether island linking (no world/chunk/scheduler access).
 *
 * <p>Projects source grid cells through live {@code DimensionType.getTeleportationScale} (never hardcoded)
 * and dilates by vanilla {@code PortalForcer} search radii (16 blocks into Nether, 128 into Overworld).
 * {@link #projectOnto} bounds work by the smaller of projected area and populated destination cells,
 * keeping bounds wide until clipping so extreme coordinates cannot wrap.
 */
public final class CrossDimProjection {

    private CrossDimProjection() {}

    public static final int NETHER_PORTAL_RADIUS = 16;
    public static final int OVERWORLD_PORTAL_RADIUS = 128;

    /** Cell key layout matching {@link RegionGrid#keyFor(int, int)}. */
    public static long cellKey(int cellX, int cellZ) {
        return (cellX & 0xFFFFFFFFL) | ((cellZ & 0xFFFFFFFFL) << 32);
    }

    public static int cellX(long cellKey) {
        return (int) cellKey;
    }

    public static int cellZ(long cellKey) {
        return (int) (cellKey >> 32);
    }

    public static int cellSizeBlocks(int gridShift) {
        return 1 << (gridShift + 4);
    }

    /** Vanilla {@code PortalForcer} search radius in destination blocks for {@code scaleSrcToDest}. */
    public static int dilationInDestBlocks(double scaleSrcToDest) {
        return scaleSrcToDest < 1.0 ? NETHER_PORTAL_RADIUS : OVERWORLD_PORTAL_RADIUS;
    }

    /** Projects {@code srcCells} into destination cell space, appending into {@code out} (unclipped). */
    public static void project(LongSet srcCells, int gridShift, double scaleSrcToDest,
                               int dilationDestBlocks, LongSet out) {
        project(srcCells, null, gridShift, scaleSrcToDest, dilationDestBlocks, out);
    }

    /**
     * Appends only projected cells present in {@code destCells} (bounded by smaller of projected area and dest size).
     */
    public static void projectOnto(LongSet srcCells, LongSet destCells, int gridShift,
                                   double scaleSrcToDest, int dilationDestBlocks, LongSet out) {
        if (destCells.isEmpty()) return;
        project(srcCells, destCells, gridShift, scaleSrcToDest, dilationDestBlocks, out);
    }

    private static void project(LongSet srcCells, LongSet destCells, int gridShift,
                                double scaleSrcToDest, int dilationDestBlocks, LongSet out) {
        if (srcCells.isEmpty()) return;
        if (!(scaleSrcToDest > 0.0) || !Double.isFinite(scaleSrcToDest)) {
            throw new IllegalArgumentException("non-positive teleportation scale: " + scaleSrcToDest);
        }
        final int cellBlocks = cellSizeBlocks(gridShift);

        LongIterator it = srcCells.iterator();
        while (it.hasNext()) {
            long key = it.nextLong();
            int cx = cellX(key);
            int cz = cellZ(key);

            long sxMin = (long) cx * cellBlocks;
            long sxEnd = sxMin + cellBlocks;
            long szMin = (long) cz * cellBlocks;
            long szEnd = szMin + cellBlocks;

            // Keep wide until clipping to int range; upper endpoint is exclusive so ceil(scaled) - 1 is last reachable
            // block.
            long cellXMin = Math.max(Integer.MIN_VALUE, (long) Math.floor(
                    (Math.floor(sxMin * scaleSrcToDest) - dilationDestBlocks) / cellBlocks));
            long cellXMax = Math.min(Integer.MAX_VALUE, (long) Math.floor(
                    (Math.ceil(sxEnd * scaleSrcToDest) - 1 + dilationDestBlocks) / cellBlocks));
            long cellZMin = Math.max(Integer.MIN_VALUE, (long) Math.floor(
                    (Math.floor(szMin * scaleSrcToDest) - dilationDestBlocks) / cellBlocks));
            long cellZMax = Math.min(Integer.MAX_VALUE, (long) Math.floor(
                    (Math.ceil(szEnd * scaleSrcToDest) - 1 + dilationDestBlocks) / cellBlocks));
            if (cellXMin > cellXMax || cellZMin > cellZMax) continue;

            long width = cellXMax - cellXMin + 1;
            long height = cellZMax - cellZMin + 1;
            if (destCells != null && width > destCells.size() / height) {
                LongIterator candidates = destCells.iterator();
                while (candidates.hasNext()) {
                    long candidate = candidates.nextLong();
                    int x = cellX(candidate);
                    int z = cellZ(candidate);
                    if (x >= cellXMin && x <= cellXMax && z >= cellZMin && z <= cellZMax) {
                        out.add(candidate);
                    }
                }
            } else {
                for (long dx = cellXMin; dx <= cellXMax; dx++) {
                    for (long dz = cellZMin; dz <= cellZMax; dz++) {
                        long candidate = cellKey((int) dx, (int) dz);
                        if (destCells == null || destCells.contains(candidate)) {
                            out.add(candidate);
                        }
                    }
                }
            }
        }
    }

    public static boolean intersects(LongSet a, LongSet b) {
        if (a.isEmpty() || b.isEmpty()) return false;
        LongSet small = a.size() <= b.size() ? a : b;
        LongSet large = small == a ? b : a;
        LongIterator it = small.iterator();
        while (it.hasNext()) {
            if (large.contains(it.nextLong())) return true;
        }
        return false;
    }

    public static boolean linked(LongSet srcCells, LongSet destCells, int gridShift,
                                 double scaleSrcToDest, int dilationDestBlocks) {
        LongOpenHashSet projected = new LongOpenHashSet(Math.max(8, Math.min(srcCells.size(), destCells.size())));
        projectOnto(srcCells, destCells, gridShift, scaleSrcToDest, dilationDestBlocks, projected);
        return !projected.isEmpty();
    }
}
