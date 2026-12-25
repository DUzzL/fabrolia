package com.axalotl.fabrolia.common.regions;

import java.util.function.Supplier;

/**
 * Main's fence over all islands for the later part of a vanilla method that begins with a wait. The islands go on
 * during that wait, and nothing of them comes between the changes that follow it.
 *
 * <p>The wait stays the one in vanilla's method: a mod may have changed what it waits for. A copy of it in front of
 * the method would wait for chunks that nobody loads.
 */
public final class LateMainFence {

    private final String operation;
    private boolean took;

    public LateMainFence(String operation) {
        this.operation = operation;
    }

    /** Runs the whole vanilla method, which reaches {@link #begin} after its wait, and then ends the fence. */
    public <T> T during(Supplier<T> vanillaMethod) {
        VanillaOutcome<T> outcome = new VanillaOutcome<>();
        Throwable failure = null;
        try {
            outcome.run(vanillaMethod);
        } catch (Throwable thrown) {
            failure = AsyncIslandPlayerTicks.publishFatalFailure(thrown);
        }
        if (took) failure = IslandCommands.releaseAllExcept(failure);
        if (failure == null) {
            try {
                RegionScheduler.commitSuccessIfHealthy(() -> {});
            } catch (Throwable peerFailure) {
                failure = peerFailure;
            }
        }
        if (failure != null) FailStops.<RuntimeException>rethrow(AsyncIslandPlayerTicks.publishFatalFailure(failure));
        return outcome.get();
    }

    /** The wait is over: no island ticks from here to the end of the method. */
    public void begin() {
        if (!IslandCommands.requiresMainFence()) return;
        if (IslandCommands.quiesceAllExcept(null)) {
            took = true;
            MainFallbackStats.FENCES.increment(operation);
        } else if (!IslandCommands.fenceWindowHeld()) {
            throw new IllegalStateException("'" + operation + "' could not establish its Main world fence");
        }
    }
}
