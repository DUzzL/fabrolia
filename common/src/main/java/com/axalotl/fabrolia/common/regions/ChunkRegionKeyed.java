package com.axalotl.fabrolia.common.regions;

/**
 * Implemented by {@code LevelChunkMixin} to cache a chunk's region-grid key alongside the grid shift
 * so config changes never serve a stale key.
 */
public interface ChunkRegionKeyed {
    long fabrolia$regionKey(int shift);
}
