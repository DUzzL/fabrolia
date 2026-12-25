package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.RunningOnDifferentThreadException;

import java.util.function.Supplier;

/**
 * Carries a vanilla-handled exception through Fabrolia's fail-stop wrappers so leases, claims, and
 * fences release normally before {@link #get} rethrows it to vanilla's caller. Errors and Fabrolia
 * failures still propagate immediately ({@link AsyncIslandPlayerTicks#vanillaContainsPacketFailure}).
 */
public final class VanillaOutcome<T> {

    private T value;
    private Exception failure;

    public void run(Supplier<T> vanillaBody) {
        try {
            value = vanillaBody.get();
        } catch (RunningOnDifferentThreadException wrongThread) {
            throw wrongThread;
        } catch (Exception thrown) {
            if (!AsyncIslandPlayerTicks.vanillaContainsPacketFailure(thrown)) throw thrown;
            failure = thrown;
        }
    }

    /** {@link #run(Supplier)} for a body without a result. */
    public void run(Runnable vanillaBody) {
        run(() -> {
            vanillaBody.run();
            return null;
        });
    }

    /** The kept exception, or null after a normal body. */
    public Exception failure() {
        return failure;
    }

    /** The body's result; throws the kept exception unchanged. */
    public T get() {
        if (failure != null) FailStops.<RuntimeException>rethrow(failure);
        return value;
    }

    /** A vanilla body in the success gate that holds nothing else. */
    public static void runIfHealthy(Runnable vanillaBody) {
        VanillaOutcome<Void> outcome = new VanillaOutcome<>();
        RegionScheduler.runSuccessBodyIfHealthy(() -> outcome.run(vanillaBody));
        outcome.get();
    }
}
