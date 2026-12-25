package com.axalotl.fabrolia.common.regions;

/**
 * Decides how much of a destination island's queued arrival backlog to release at its unit head.
 *
 * <p>Releases the entire prefix present under the queue monitor: every queued cohort was sealed by a
 * completed source pass and is causally prior to the destination's upcoming entity phase. Rate-limiting
 * to one cohort per destination tick lets falling blocks land on the End platform before the next
 * cohort's {@code createEndPlatform(dropResources=true)} destroys them. Ops appended during the phase
 * remain for the next unit head.
 */
public final class ArrivalReleaseRule {

    private ArrivalReleaseRule() {}

    /** Index-addressable view of the queued ops. */
    public interface Queue {
        int size();
        /** Clock domain the op's source epoch was read from; 0 = wall. */
        long sourceDomain(int i);
        /** Source simulation epoch, or negative if unknown. */
        long sourceTick(int i);
    }

    /** Returns how many leading ops from the captured snapshot to release now (the whole causal prefix). */
    public static int prefix(Queue ops) {
        return ops.size();
    }
}
