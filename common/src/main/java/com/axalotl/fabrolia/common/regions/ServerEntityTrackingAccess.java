package com.axalotl.fabrolia.common.regions;

/** Publication identity of a ServerEntity, independent of its packet synchronizer. */
public interface ServerEntityTrackingAccess {
    /** Called once by the enclosing TrackedEntity before registration. Never cleared on retirement. */
    void fabrolia$bindPublicationTracker(IslandTrackedEntityAccess tracker);

    /** Exact tracker and monitor, or the vanilla synchronizer for a standalone ServerEntity. */
    Object fabrolia$publicationOwner();
}
