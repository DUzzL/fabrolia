package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.ParallelProcessor;
import net.minecraft.server.MinecraftServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;

/**
 * Routes cross-island or server-wide mod calls made inside an island tick (dimension teleports,
 * respawns, foreign entity/block writes, commands, server saves) onto Main under the all-island fence.
 *
 * <p>The coordinator parks so the mod receives the result or exception at the same point of the tick;
 * mod-owned threads wait via {@link ForeignThreadHandoff}. Workers that cannot park (parallel helpers,
 * shared-lease holders, Nether transfers, or threads in a {@link LockCircle}) defer the call to Main after the tick and
 * return a fallback — a deliberate deviation from vanilla order.
 */
public final class IslandMainCall {

    private static final Logger LOGGER = LoggerFactory.getLogger("Fabrolia-ModCalls");

    private static final Set<String> REPORTED = ConcurrentHashMap.newKeySet();

    // Read by /fabrolia regions debug cmdstats.
    static final LongAdder PARKED = new LongAdder();
    static final LongAdder LATER = new LongAdder();
    static final LongAdder LOOKS = new LongAdder();
    static final LongAdder LOOKS_ALONE = new LongAdder();

    private IslandMainCall() {}

    /** True on a region worker beside live islands (Nether transfers already own both sides). */
    public static boolean inIslandTick() {
        return Thread.currentThread() instanceof RegionWorkerThread && RegionScheduler.asyncLive()
                && NetherPortalTransfers.currentTransfer() == null;
    }

    /** {@link #inIslandTick} or a Nether transfer on a region worker, whose claims cover its two sides only. */
    public static boolean onIslandThread() {
        return Thread.currentThread() instanceof RegionWorkerThread && RegionScheduler.asyncLive();
    }

    /** {@link #onIslandThread}, or a mod-owned thread beside running islands. */
    public static boolean besideMain() {
        return onIslandThread() || ForeignThreadHandoff.isForeign(ParallelProcessor.getServer());
    }

    static IslandRegistry.PIsland runningIsland() {
        if (!(Thread.currentThread() instanceof RegionWorkerThread worker)) return null;
        EpochDomain domain = worker.currentDomain;
        if (domain == null && worker.currentRegion != null) domain = worker.currentRegion.domain;
        return domain == null ? null : domain.owner;
    }

    /** Runs {@code vanillaCall} on Main (or defers it and returns {@code unanswered} if this thread cannot park). */
    public static <T> T call(String label, Supplier<T> vanillaCall, Supplier<T> unanswered) {
        if (CrowdRandom.ENABLED) MobTurn.gate("main");
        if (!(Thread.currentThread() instanceof RegionWorkerThread worker)) {
            MinecraftServer server = ParallelProcessor.getServer();
            return ForeignThreadHandoff.isForeign(server)
                    ? ForeignThreadHandoff.callOnMain(server, label, vanillaCall, unanswered.get()) : vanillaCall.get();
        }
        report(label);
        VanillaOutcome<T> outcome = parked(worker, label, vanillaCall);
        if (outcome != null) return outcome.get();
        LATER.increment();
        RegionScheduler.enqueueMainOnlyLater(() -> runLater(label, vanillaCall));
        return unanswered.get();
    }

    public static <T> T exact(String label, Supplier<T> body) {
        return exact(label, body, () -> { throw new IllegalStateException("No mod coordinator for " + label); });
    }

    /** {@code otherwise} runs here if this thread cannot park, or holds a lock that Main or another island waits for. */
    public static <T> T exact(String label, Supplier<T> body, Supplier<T> otherwise) {
        if (!(Thread.currentThread() instanceof RegionWorkerThread worker)) return body.get();
        var outcome = parkedNow(worker, label, body, IslandCommands.ModCall.EXACT);
        return outcome == null ? otherwise.get() : outcome.get();
    }

    public static void run(String label, Runnable vanillaCall) {
        call(label, () -> {
            vanillaCall.run();
            return null;
        }, () -> null);
    }

    /** {@link #call} for immediate changes; runs inline if this thread cannot park. */
    public static <T> T callNow(String label, Supplier<T> vanillaCall) {
        if (CrowdRandom.ENABLED) MobTurn.gate("main");
        if (!(Thread.currentThread() instanceof RegionWorkerThread worker)) return vanillaCall.get();
        report(label);
        VanillaOutcome<T> outcome = parked(worker, label, vanillaCall);
        return outcome == null ? vanillaCall.get() : outcome.get();
    }

    public static void runNow(String label, Runnable vanillaCall) {
        callNow(label, () -> {
            vanillaCall.run();
            return null;
        });
    }

    static boolean lookGoesOn() {
        return IslandCommands.looksOn(runningIsland());
    }

    /** Holds all islands on Main across a foreign read followed by a conditional {@link #changeSeen}. */
    static void look(String label) {
        if (!IslandCommands.LEASE_ENABLED || !(Thread.currentThread() instanceof RegionWorkerThread worker)
                || holdsSharedLease(worker) || lookGoesOn()) return;
        IslandRegistry.PIsland island = runningIsland();
        report(label);
        // Main cannot hold in the middle of a claim or function of its own; the second try catches the gap.
        for (int tries = 0; tries < 2; tries++) {
            if (parkedNow(worker, label, () -> null, IslandCommands.ModCall.LOOK) == null) break;
            if (IslandCommands.looksOn(island)) {
                LOOKS.increment();
                return;
            }
        }
        LOOKS_ALONE.increment();
    }

    /**
     * Runs the write after {@link #look}; runs inline if Main's hold ended so the foreign island cannot advance first.
     */
    static <T> T changeSeen(String label, Supplier<T> vanillaCall) {
        if (!(Thread.currentThread() instanceof RegionWorkerThread worker)) return vanillaCall.get();
        VanillaOutcome<T> outcome = holdsSharedLease(worker) ? null
                : parkedNow(worker, label, vanillaCall, IslandCommands.ModCall.SEEN);
        return outcome == null ? vanillaCall.get() : outcome.get();
    }

    /** Runs {@code body} on Main at this point of the island tick; returns {@code false} if this thread cannot park. */
    public static boolean runHere(String label, Runnable body) {
        return Thread.currentThread() instanceof RegionWorkerThread worker && !holdsSharedLease(worker)
                && runParked(worker, label, body);
    }

    /** {@link #runHere} inside a function pass for non-command-state work; keeps {@link CommandState}'s read lease. */
    public static boolean runInPass(String label, Runnable body) {
        return Thread.currentThread() instanceof RegionWorkerThread worker && !worker.commandStateInline
                && !FunctionAnalyzer.leasedByCurrentThread() && runParked(worker, label, body);
    }

    private static boolean runParked(RegionWorkerThread worker, String label, Runnable body) {
        VanillaOutcome<Void> outcome = parkedNow(worker, label, () -> {
            body.run();
            return null;
        });
        if (outcome == null) return false;
        outcome.get();
        return true;
    }

    private static <T> VanillaOutcome<T> parked(RegionWorkerThread worker, String label, Supplier<T> vanillaCall) {
        return holdsSharedLease(worker) ? null : parkedNow(worker, label, vanillaCall);
    }

    private static <T> VanillaOutcome<T> parkedNow(RegionWorkerThread worker, String label, Supplier<T> vanillaCall) {
        return parkedNow(worker, label, vanillaCall, IslandCommands.ModCall.ALONE);
    }

    private static <T> VanillaOutcome<T> parkedNow(RegionWorkerThread worker, String label, Supplier<T> vanillaCall,
                                                   IslandCommands.ModCall kind) {
        // Main could not take the islands that a transfer keeps while it waits.
        if (NetherPortalTransfers.currentTransfer() != null) return null;
        EpochDomain domain = worker.currentDomain;
        IslandRegistry.PIsland island = domain == null ? null : domain.owner;
        RegionizedServer runtime = island == null ? null : RegionScheduler.forLevel(island.domainLevel());
        if (runtime == null || IslandCommands.exclusiveCoordinatorIsland(runtime.level) != island) return null;
        VanillaOutcome<T> outcome = new VanillaOutcome<>();
        if (!IslandCommands.routeModCall(runtime, island, label,
                () -> IslandFunctionScope.runUnscoped(() -> outcome.run(vanillaCall)), kind)) return null;
        PARKED.increment();
        return outcome;
    }

    /** Main's work can need the write side of a lease that this thread shares with other readers. */
    private static boolean holdsSharedLease(RegionWorkerThread worker) {
        return worker.functionScope != null || worker.commandStateInline
                || CommandState.readByCurrentThread() || FunctionAnalyzer.leasedByCurrentThread();
    }

    private static void runLater(String label, Supplier<?> vanillaCall) {
        VanillaOutcome<Object> outcome = new VanillaOutcome<>();
        AsyncIslandPlayerTicks.runFencedMainMutation(label, () -> outcome.run(vanillaCall::get));
        if (outcome.failure() != null) {
            LOGGER.error("[async-islands] {} failed after its island tick", label, outcome.failure());
        }
    }

    private static void report(String label) {
        if (!REPORTED.add(label)) return;
        StringBuilder caller = new StringBuilder();
        Throwable origin = new Throwable("origin of the call");
        if (RegionAccessDetector.classify(origin.getStackTrace(), null, null, caller)
                == RegionAccessDetector.CrossDomainOrigin.MOD_CROSS_DOMAIN_WRITE) {
            LOGGER.info("[async-islands] {} by {} runs on the server thread, because it reaches beyond the"
                    + " island whose tick makes it (logged once)", label, caller);
        } else {
            LOGGER.warn("[async-islands] {} in an island's tick runs on the server thread (logged once)",
                    label, origin);
        }
    }
}
