package com.axalotl.fabrolia.common.regions;

/**
 * Duck installed on {@code ServerEntity}: the {@code ChunkMap.TrackedEntity} that created it.
 *
 * <p>Vanilla hands the tracker over as the synchronizer, but a mod may wrap that object (Polymer
 * wraps the synchronizer of every tracker). The tracker's monitor, its venue and its pairings
 * therefore hang on this reference, never on the synchronizer.</p>
 */
public interface ServerEntityTrackerAccess {

    /** Called once, at the end of the tracker's constructor. */
    void fabrolia$bindTracker(IslandTrackedEntityAccess tracker);

    /** The tracker, or the synchronizer of a {@code ServerEntity} that no tracker created. */
    Object fabrolia$tracker();
}
