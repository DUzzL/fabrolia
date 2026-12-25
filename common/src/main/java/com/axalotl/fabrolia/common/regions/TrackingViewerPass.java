package com.axalotl.fabrolia.common.regions;

import java.util.Iterator;
import java.util.Set;

/**
 * Per-viewer diff step of the VMP tracker tick: reconciles {@code inRange} against the viewer's
 * {@code tracked} set while skipping provable no-op {@code updatePlayer}/{@code removePlayer} calls.
 * {@code tracked} is viewer-confined; {@code inRange} is read-only for the pass.
 */
public final class TrackingViewerPass {

    private TrackingViewerPass() {}

    public interface Trackers<T> {
        boolean retired(T tracker);

        boolean moved(T tracker);

        boolean pairingCurrent(T tracker);

        boolean absentAndIdle(T tracker);

        void updatePlayer(T tracker);

        void removePlayer(T tracker);
    }

    public static <T> void run(boolean viewerMoved, Set<T> inRange, Set<T> tracked, Trackers<T> trackers) {
        Iterator<T> iterator = tracked.iterator();
        while (iterator.hasNext()) {
            T tracker = iterator.next();
            if (inRange.contains(tracker)) {
                handle(viewerMoved, tracker, trackers);
                continue;
            }
            if (!trackers.retired(tracker) && !trackers.absentAndIdle(tracker)) {
                trackers.removePlayer(tracker);
            }
            iterator.remove();
        }
        for (T tracker : inRange) {
            if (tracked.contains(tracker)) continue;
            handle(viewerMoved, tracker, trackers);
            tracked.add(tracker);
        }
    }

    private static <T> void handle(boolean viewerMoved, T tracker, Trackers<T> trackers) {
        if ((viewerMoved || trackers.moved(tracker)) && !trackers.pairingCurrent(tracker)) {
            trackers.updatePlayer(tracker);
        }
    }

    /** Vanilla {@code TrackedEntity.updatePlayer} distance check. */
    public static boolean inVanillaRange(double dx, double dz, int effectiveRange, int viewDistance) {
        double visibleRange = Math.min(effectiveRange, viewDistance * 16);
        return dx * dx + dz * dz <= visibleRange * visibleRange;
    }
}
