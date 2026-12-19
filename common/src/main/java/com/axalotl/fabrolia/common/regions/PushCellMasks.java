package com.axalotl.fabrolia.common.regions;

import net.minecraft.world.phys.AABB;

import java.util.Arrays;

/**
 * A conservative 4 x 4 x 4 broad phase over one ordered section snapshot. A box's
 * cell coverage is the product of its three axis ranges, so each group of 64
 * ordinals needs only twelve slab masks. Exact intersection remains with the caller.
 */
final class PushCellMasks {
    private static final int SLABS_PER_AXIS = 4;
    private static final int SLABS_PER_WORD = 3 * SLABS_PER_AXIS;
    private static final int AXIS_MASK = (1 << SLABS_PER_AXIS) - 1;
    private static final long ALL_SLABS = (1L << SLABS_PER_WORD) - 1;

    private final int size;
    private final double middleX;
    private final double middleY;
    private final double middleZ;
    private final long[] slabMasks;
    private final short[] projections;

    PushCellMasks(int size, AABB anchor) {
        this.size = size;
        this.middleX = sectionMiddle(anchor.minX, anchor.maxX);
        this.middleY = sectionMiddle(anchor.minY, anchor.maxY);
        this.middleZ = sectionMiddle(anchor.minZ, anchor.maxZ);
        this.slabMasks = new long[Math.ceilDiv(size, Long.SIZE) * SLABS_PER_WORD];
        this.projections = new short[size];
    }

    /** Build disjoint word ranges from the same snapshot; join their writes before querying the masks. */
    void build(AABB[] boxes, int firstWord, int endWord) {
        Arrays.fill(slabMasks, firstWord * SLABS_PER_WORD, endWord * SLABS_PER_WORD, 0L);
        for (int word = firstWord; word < endWord; word++) {
            int offset = word * SLABS_PER_WORD;
            int first = word * Long.SIZE;
            int count = Math.min(Long.SIZE, size - first);
            for (int bit = 0; bit < count; bit++) {
                long member = 1L << bit;
                int slabs = (int) projection(boxes[first + bit]);
                projections[first + bit] = (short) slabs;
                while (slabs != 0) {
                    slabMasks[offset + Integer.numberOfTrailingZeros(slabs)] |= member;
                    slabs &= slabs - 1;
                }
            }
        }
    }

    long projection(AABB box) {
        // EntitySection calls intersects on the candidate's box, which a subclass can override.
        if (box.getClass() != AABB.class) return ALL_SLABS;
        int x = axisProjection(box.minX, box.maxX, middleX);
        int y = axisProjection(box.minY, box.maxY, middleY);
        int z = axisProjection(box.minZ, box.maxZ, middleZ);
        return x | (y << SLABS_PER_AXIS) | (z << (2 * SLABS_PER_AXIS));
    }

    long captured(int ordinal) { return projections[ordinal]; }

    boolean covers(long originalProjection, AABB next) {
        return (projection(next) & ~originalProjection) == 0;
    }

    /** Bit k represents ordinal (word * 64 + k), including in the partial final word. */
    long candidates(int word, long queryProjection) {
        int offset = word * SLABS_PER_WORD;
        int query = (int) queryProjection;
        long matching = select(offset, query & AXIS_MASK);
        if (matching == 0) return 0;
        matching &= select(offset + SLABS_PER_AXIS, (query >>> SLABS_PER_AXIS) & AXIS_MASK);
        if (matching == 0) return 0;
        return matching & select(offset + 2 * SLABS_PER_AXIS, (query >>> (2 * SLABS_PER_AXIS)) & AXIS_MASK);
    }

    int words() {
        return slabMasks.length / SLABS_PER_WORD;
    }

    /** Evaluate once after build. If a cell contains most of the boxes, scanning the pile is cheaper. */
    boolean useful() {
        if (size < 2) return false;
        // A slab containing >= 15/16 on each axis implies that >= 13/16 share the resulting cell.
        int crowded = size - size / 16;
        for (int axis = 0; axis < SLABS_PER_WORD; axis += SLABS_PER_AXIS) {
            if (!hasCrowdedSlab(axis, crowded)) return true;
        }
        return false;
    }

    private long select(int offset, int slabs) {
        long result = 0;
        while (slabs != 0) {
            result |= slabMasks[offset + Integer.numberOfTrailingZeros(slabs)];
            slabs &= slabs - 1;
        }
        return result;
    }

    private boolean hasCrowdedSlab(int axis, int crowded) {
        for (int slab = 0; slab < SLABS_PER_AXIS; slab++) {
            int count = 0;
            for (int i = axis + slab; i < slabMasks.length; i += SLABS_PER_WORD) {
                count += Long.bitCount(slabMasks[i]);
            }
            if (count >= crowded) return true;
        }
        return false;
    }

    private static double sectionMiddle(double min, double max) {
        // Halve before adding; the int conversion saturates distant sections and maps NaN to zero.
        int section = (int) Math.floor((min * 0.5 + max * 0.5) / 16.0);
        return section * 16.0 + 8.0;
    }

    private static int axisProjection(double min, double max, double middle) {
        // Closed slabs meet at middle +/- 4 and middle itself; the outer two extend to infinity.
        // An unordered (NaN) bound cannot rule out either side.
        int fromMin = min > middle ? (min > middle + 4.0 ? 0b1000 : 0b1100)
                : (min > middle - 4.0 ? 0b1110 : 0b1111);
        int throughMax = max < middle ? (max < middle - 4.0 ? 0b0001 : 0b0011)
                : (max < middle + 4.0 ? 0b0111 : 0b1111);
        return fromMin & throughMax;
    }
}
