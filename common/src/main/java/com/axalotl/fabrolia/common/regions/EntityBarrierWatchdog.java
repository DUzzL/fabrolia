package com.axalotl.fabrolia.common.regions;

/**
 * Deterministic state machine for one island entity-barrier wait.
 *
 * <p>The only progress version is the barrier's own monotonic pending count.
 * Work completed for another island, an empty poll, and a no-op helper never
 * renew this deadline.  An exact ready receipt or member claim is instead an
 * in-flight ownership proof: it prevents a leak verdict without pretending
 * progress occurred.  One accepted recovery receipt gets one fresh window for
 * the unchanged pending version; a later unchanged, unwitnessed expiry is
 * terminal.
 */
final class EntityBarrierWatchdog {
    static final long DEADLINE_NANOS = 3_000_000_000L;
    private static final long UNWITNESSED_HEAL_NANOS = 80_000L;

    enum Action {
        WAIT,
        HEAL,
        FAIL
    }

    private int observedPending;
    private long windowStartedNanos;
    private long unwitnessedSinceNanos;
    private boolean unwitnessed;
    private boolean healAttemptedForVersion;

    EntityBarrierWatchdog(int pending, long nowNanos) {
        if (pending < 0) throw new IllegalArgumentException("negative entity pending");
        observedPending = pending;
        windowStartedNanos = nowNanos;
    }

    Action observe(int pending, long nowNanos, boolean exactWitness) {
        observeOwnProgress(pending, nowNanos);
        if (exactWitness) {
            unwitnessed = false;
            return Action.WAIT;
        }
        if (healAttemptedForVersion) {
            return nowNanos - windowStartedNanos > DEADLINE_NANOS
                    ? Action.FAIL : Action.WAIT;
        }
        // Physical joins may help work in a tight loop; detached joins poll
        // only when a carrier is available. Neither poll count measures a stall.
        if (!unwitnessed) {
            unwitnessed = true;
            unwitnessedSinceNanos = nowNanos;
            return Action.WAIT;
        }
        return nowNanos - unwitnessedSinceNanos >= UNWITNESSED_HEAL_NANOS
                ? Action.HEAL : Action.WAIT;
    }

    /**
     * Complete this version's one HEAL action. Only an accepted recovery
     * renews the deadline. A no-op heal at an already-expired, unwitnessed
     * version proves no recovery exists and therefore fails immediately.
     */
    Action afterHeal(int pending, int acceptedRecoveries, long nowNanos,
                     boolean exactWitness) {
        boolean progressed = observeOwnProgress(pending, nowNanos);
        if (progressed) return Action.WAIT;
        healAttemptedForVersion = true;
        if (acceptedRecoveries > 0) {
            windowStartedNanos = nowNanos;
            return Action.WAIT;
        }
        if (exactWitness || nowNanos - windowStartedNanos <= DEADLINE_NANOS) {
            return Action.WAIT;
        }
        return Action.FAIL;
    }

    private boolean observeOwnProgress(int pending, long nowNanos) {
        if (pending < 0) {
            throw new IllegalStateException("negative entity barrier pending=" + pending);
        }
        if (pending > observedPending) {
            throw new IllegalStateException(
                    "entity barrier pending increased inside one dispatch: old="
                            + observedPending + " new=" + pending);
        }
        if (pending == observedPending) return false;
        observedPending = pending;
        windowStartedNanos = nowNanos;
        unwitnessed = false;
        healAttemptedForVersion = false;
        return true;
    }
}
