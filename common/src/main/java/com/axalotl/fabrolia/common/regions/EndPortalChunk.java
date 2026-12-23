package com.axalotl.fabrolia.common.regions;

/**
 * Implemented by LevelChunkMixin: whether an End portal or an End gateway has been in the chunk since it was loaded.
 * Hardly any chunk holds one, and then {@link EntityStepReach} need not go through all hoppers of a sorting system
 * for every falling block and every arrow.
 */
public interface EndPortalChunk {

    boolean fabrolia$hasHeldEndPortal();
}
