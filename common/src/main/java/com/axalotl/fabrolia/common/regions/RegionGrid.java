package com.axalotl.fabrolia.common.regions;

import net.minecraft.world.level.ChunkPos;

/**
 * Fixed-grid region key: each cell covers {@code (2^shift) x (2^shift)} chunks (default shift 3 =
 * 8x8 chunks = 128x128 blocks). Packing matches {@code ChunkPos.pack} (low 32 bits x, high 32 z).
 */
public final class RegionGrid {
    public static final int DEFAULT_SHIFT = 3;
    public final int shift;

    public RegionGrid(int shift) {
        if (shift < 0 || shift > 10) {
            throw new IllegalArgumentException("shift out of range: " + shift);
        }
        this.shift = shift;
    }

    public long keyFor(int chunkX, int chunkZ) {
        long rx = (chunkX >> shift);
        long rz = (chunkZ >> shift);
        return (rx & 0xFFFFFFFFL) | ((rz & 0xFFFFFFFFL) << 32);
    }

    public long keyFor(long packedChunkPos) {
        int cx = (int) packedChunkPos;
        int cz = (int) (packedChunkPos >> 32);
        return keyFor(cx, cz);
    }

    public long keyFor(ChunkPos pos) {
        return keyFor(pos.pack());
    }

    public int regionX(long regionKey) { return (int) regionKey; }
    public int regionZ(long regionKey) { return (int) (regionKey >> 32); }
}
