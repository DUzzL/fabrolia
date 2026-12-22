package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.RunningOnDifferentThreadException;

import java.util.function.Supplier;

/**
 * Carries an exception that a vanilla caller handles through Fabrolia's success-only wrappers.
 *
 * <p>Vanilla catches an ordinary exception around a player's connection tick, packet, login, command and
 * chunk unload, and goes on: it disconnects that player, reports a failed command or logs the chunk. A
 * listener of another mod that throws there costs one player, not the server. Fabrolia's wrappers around
 * the same bodies hold leases, claims and fences and treat everything their body throws as the end of the
 * server. So the body keeps such an exception as a value ({@link #run}), the wrapper ends as after a
 * normal body and releases what it holds, and {@link #get} throws the exception where vanilla's method
 * would have thrown it. Where no vanilla caller catches it, the next Fabrolia boundary above still stops
 * the server, as vanilla crashes there.
 *
 * <p>Errors, failures of Fabrolia's own code and everything after a selected fatal are not held back
 * ({@link AsyncIslandPlayerTicks#vanillaContainsPacketFailure}).
 */
public final class VanillaOutcome<T> {

    private T value;
    private Exception failure;

    /** Runs the vanilla body once and keeps its result or the exception vanilla's caller handles. */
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
    public static <T> T callIfHealthy(Supplier<T> vanillaBody) {
        VanillaOutcome<T> outcome = new VanillaOutcome<>();
        RegionScheduler.runSuccessBodyIfHealthy(() -> outcome.run(vanillaBody));
        return outcome.get();
    }

    /** {@link #callIfHealthy} for a body without a result. */
    public static void runIfHealthy(Runnable vanillaBody) {
        VanillaOutcome<Void> outcome = new VanillaOutcome<>();
        RegionScheduler.runSuccessBodyIfHealthy(() -> outcome.run(vanillaBody));
        outcome.get();
    }
}
