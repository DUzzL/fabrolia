package com.axalotl.fabrolia.common.utils;

/**
 * Duck interface on package-private {@code PoiManager$DistanceTracker} for deferred village
 * distance-graph updates (see {@code PoiDistanceTrackerMixin}).
 */
public interface FabroliaPoiTracker {

    /** Records a changed section under the pending-set leaf monitor; safe while holding a POI lock. */
    void fabrolia$enqueueTrackerUpdate(long sectionPos);

    /** Drains enqueued updates under the tracker monitor; call with no POI section/storage lock held. */
    void fabrolia$drainTrackerUpdates();
}
