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
 * Work that the code of another mod starts inside an island's tick and that the island may not do
 * itself: a player's teleport to another dimension or a respawn, a change of a player, mob or block of
 * another island, a command or function that can reach everywhere, a save of the whole server.
 *
 * <p>In vanilla every event handler and mixin of a mod runs on the server thread, which owns the whole
 * world. Here it runs on the worker that ticks its island. The island's coordinator parks inside the
 * mod's call, Main runs the vanilla method under the all-island fence, and the mod goes on with its
 * result or exception at the same point of the tick, as in vanilla.
 *
 * <p>A thread that a mod starts itself, such as the callback of a web request, waits for Main in the same
 * way while islands run ({@link ForeignThreadHandoff}).
 *
 * <p>A worker that cannot park leaves the work to Main, which does it after this island tick, and gets
 * the answer that the caller names for this case: a parallel entity helper, a function that runs under a
 * shared lease, or a coordinator that holds a lock which Main or another island waits for
 * ({@link LockCircle}). This is a deviation from vanilla's order.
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

    /** True on a region worker beside live islands. A Nether transfer owns both of its sides already. */
    public static boolean inIslandTick() {
        return Thread.currentThread() instanceof RegionWorkerThread && RegionScheduler.asyncLive()
                && NetherPortalTransfers.currentTransfer() == null;
    }

    /** {@link #inIslandTick}, or a thread of another mod beside the running islands. */
    public static boolean besideMain() {
        return inIslandTick() || ForeignThreadHandoff.isForeign(ParallelProcessor.getServer());
    }

    /** The island whose tick runs on this region worker; null for a worker of the global domain. */
    static IslandRegistry.PIsland runningIsland() {
        if (!(Thread.currentThread() instanceof RegionWorkerThread worker)) return null;
        EpochDomain domain = worker.currentDomain;
        if (domain == null && worker.currentRegion != null) domain = worker.currentRegion.domain;
        return domain == null ? null : domain.owner;
    }

    /**
     * Runs {@code vanillaCall} on Main and returns its result or throws its exception.
     *
     * @param unanswered the result where the call has to wait until this island tick is over
     */
    public static <T> T call(String label, Supplier<T> vanillaCall, Supplier<T> unanswered) {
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

    /** {@link #call} for a method without a result. */
    public static void run(String label, Runnable vanillaCall) {
        call(label, () -> {
            vanillaCall.run();
            return null;
        }, () -> null);
    }

    /**
     * {@link #call} for a change that the caller relies on at once, such as the removal of an item that it
     * took. A thread that cannot park makes the change itself.
     */
    public static <T> T callNow(String label, Supplier<T> vanillaCall) {
        if (!(Thread.currentThread() instanceof RegionWorkerThread worker)) return vanillaCall.get();
        report(label);
        VanillaOutcome<T> outcome = parked(worker, label, vanillaCall);
        return outcome == null ? vanillaCall.get() : outcome.get();
    }

    /** {@link #callNow} for a method without a result. */
    public static void runNow(String label, Runnable vanillaCall) {
        callNow(label, () -> {
            vanillaCall.run();
            return null;
        });
    }

    /** Whether Main still holds all islands since the last {@link #look}. Then this look is under the same hold. */
    static boolean lookGoesOn() {
        return IslandCommands.looksOn(runningIsland());
    }

    /**
     * The tick is about to look at something that another island ticks, such as the items of a distant player, and
     * may change it by what it sees. In vanilla nothing happens between the two. From here Main holds all islands,
     * until the tick has made its change ({@link #changeSeen}) or goes on with something else.
     */
    static void look(String label) {
        if (!IslandCommands.LEASE_ENABLED || !(Thread.currentThread() instanceof RegionWorkerThread worker)
                || holdsSharedLease(worker) || lookGoesOn()) return;
        IslandRegistry.PIsland island = runningIsland();
        report(label);
        // Main cannot hold in the middle of a claim or a bounded wait of its own; the next try is outside of it.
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
     * {@link #callNow} for a change that relies on what the tick saw after {@link #look}. Where Main no longer holds,
     * this thread makes the change at once: a wait for Main would only give the other island time to go on.
     */
    static <T> T changeSeen(String label, Supplier<T> vanillaCall) {
        if (!(Thread.currentThread() instanceof RegionWorkerThread worker)) return vanillaCall.get();
        VanillaOutcome<T> outcome = holdsSharedLease(worker) ? null
                : parkedNow(worker, label, vanillaCall, IslandCommands.ModCall.SEEN);
        return outcome == null ? vanillaCall.get() : outcome.get();
    }

    /**
     * Lets Main run {@code body} at this point of the island's tick. A caller that has another place for the work
     * uses this instead of {@link #run}.
     *
     * @return false when this thread cannot wait for Main; {@code body} did not run then
     */
    public static boolean runHere(String label, Runnable body) {
        return Thread.currentThread() instanceof RegionWorkerThread worker && !holdsSharedLease(worker)
                && runParked(worker, label, body);
    }

    /**
     * {@link #runHere} inside a line of a function pass, for work that changes no command state. The pass keeps its
     * read side of {@link CommandState} meanwhile; a writer gives up after its bound and takes the fence.
     */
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

    /** The finished call, or null when this thread could not wait for Main. */
    private static <T> VanillaOutcome<T> parked(RegionWorkerThread worker, String label, Supplier<T> vanillaCall) {
        return holdsSharedLease(worker) ? null : parkedNow(worker, label, vanillaCall);
    }

    private static <T> VanillaOutcome<T> parkedNow(RegionWorkerThread worker, String label, Supplier<T> vanillaCall) {
        return parkedNow(worker, label, vanillaCall, IslandCommands.ModCall.ALONE);
    }

    private static <T> VanillaOutcome<T> parkedNow(RegionWorkerThread worker, String label, Supplier<T> vanillaCall,
                                                   IslandCommands.ModCall kind) {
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
