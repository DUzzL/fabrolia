package com.axalotl.fabrolia.common.regions;

/** Fails generation-fatally before a live causal region participant can block waiting on physical Main. */
public final class RegionMainBlockingWaitGuard {
    private RegionMainBlockingWaitGuard() {}

    public static void failIfCurrentThreadParticipates(String operation) {
        if (!RegionScheduler.isActive() || !currentThreadParticipates()) return;

        Thread current = Thread.currentThread();
        IllegalStateException violation = new IllegalStateException(
                "causal region participant attempted a blocking physical-Main wait: "
                        + operation + " [thread=" + current.getName() + "]");
        Throwable winner = RegionScheduler.publishFatalAndSelectWinner(violation);
        FailStops.<RuntimeException>rethrow(winner);
    }

    static boolean currentThreadParticipates() {
        Thread current = Thread.currentThread();
        boolean workerSurface = current instanceof RegionWorkerThread worker
                // Dense fan-out helpers publish currentRegion even though another
                // thread owns the enclosing island/unit claim.
                && (worker.currentRegion != null || worker.currentDomain != null);
        return hasParticipationWitness(
                workerSurface,
                RegionWorkerPool.currentThreadHasLiveCausalStep(),
                RegionScheduler.currentThreadHoldsLiveIslandClaim());
    }

    static boolean hasParticipationWitness(boolean workerSurface,
                                           boolean liveCausalStep,
                                           boolean liveIslandClaim) {
        return workerSurface || liveCausalStep || liveIslandClaim;
    }
}
