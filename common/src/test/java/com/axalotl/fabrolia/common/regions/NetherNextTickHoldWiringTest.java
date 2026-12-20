package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import static com.axalotl.fabrolia.common.testsupport.TestSources.commonRegionsSource;
import static com.axalotl.fabrolia.common.testsupport.TestSources.commonSource;
import static com.axalotl.fabrolia.common.testsupport.TestSources.section;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Vanilla resolves a portal inside the entity's tick, so a slow destination stalls the server and
 * no game tick passes. Main holds its next tick while an accepted Nether cohort is queued, and keeps
 * serving the post-tick boundary and pending topology rebuilds inside that wait (world eater report,
 * 2026-12-18).
 */
class NetherNextTickHoldWiringTest {

    @Test
    void mainsNextTickWaitAsksTheNetherHold() throws Exception {
        String mixin = commonSource("mixin/server/MinecraftServerMixin.java");
        String wait = section(mixin, "private void fabrolia$markExactTopLevelManagedBlock(", "@WrapOperation(");
        int gate = wait.indexOf("BooleanSupplier nextTick = () -> done.getAsBoolean() && !MainClock.awaitsIslands(server)");
        int hold = wait.indexOf("&& !NetherPortalTransfers.holdsNextTick(server);", gate);
        int call = wait.indexOf("original.call(server, nextTick)", hold);
        assertTrue(gate > 0 && hold > gate && call > hold,
                "vanilla's next-tick condition first, then the islands finish Main's tick, and only then may "
                        + "a queued cohort, sealed by those units, hold the tick");
    }

    @Test
    void aHeldTickParksInsteadOfSpinning() throws Exception {
        String mixin = commonSource("mixin/server/MinecraftServerMixin.java");
        String wait = section(mixin, "private void fabrolia$wakeAtDeferralBound(", "@Inject(method = \"pollTask()Z\"");
        int park = wait.indexOf("if (nanos <= 0L && (NetherPortalTransfers.holdingNextTick() || MainClock.awaitingIslands())) {");
        int clamp = wait.indexOf("original.call(blocker, PlayerTickOrder.clampTaskWait(nanos));", park);
        assertTrue(park > 0 && clamp > park, "vanilla's 100 us stall park, before a nearer deferral bound clamps it");
    }

    @Test
    void theHoldServesThePostTickBoundaryAndOnlyAcceptedHeads() throws Exception {
        String transfers = commonRegionsSource("NetherPortalTransfers.java");
        String hold = section(transfers, "public static boolean holdsNextTick(MinecraftServer current) {",
                "private static void endHold() {");
        assertTrue(hold.contains("!current.isRunning()"), "a stopping server is never held");
        int served = hold.indexOf("RegionScheduler.repeatPostTickBoundary(current);");
        int rebuilt = hold.indexOf("RegionScheduler.rebuildPendingTopologyWhileHeld(current);", served);
        assertTrue(served > 0 && rebuilt > served,
                "a waiting cohort can need a preparation turn, a parked coordinator's claim, and then "
                        + "the rebuild that adopts its freshly loaded destination into an island");
        int stamped = hold.indexOf("holdServedAt = now;", rebuilt);
        assertTrue(stamped > rebuilt, "passes are spaced from the end of the previous pass");
        int overdue = hold.indexOf("long overdue = Util.getNanos() - current.getNextTickTime();");
        int bound = hold.indexOf("overdue >= holdLimitNanos", overdue);
        int released = hold.indexOf("releaseHeldHeads();", bound);
        assertTrue(overdue > 0 && bound > overdue && released > bound,
                "a hold is bounded on the watchdog's measure: its heads stop holding, the world runs on");
        String limit = section(transfers, "private static long releaseBound(MinecraftServer current) {",
                "private static void trackQuiet(long now) {");
        assertTrue(limit.contains("dedicated.getMaxTickLength() > 0L")
                        && limit.contains("Math.min(HOLD_RELEASE_NANOS, dedicated.getMaxTickLength() * 1_000_000L / 2L)"),
                "a lower max-tick-time lowers the bound, so the watchdog never fires first");
        String head = section(transfers, "private static boolean holdsWorld(Source source) {",
                "private static void releaseHeldHeads() {");
        assertTrue(head.contains("source.queue.acceptedHead()"), "only an accepted head holds; reading it acquires nothing");
        assertTrue(head.contains("head.getFirst().holdReleased"), "a released head never holds again");
        assertTrue(head.contains("players.waitsForPlayers()"),
                "a head whose player waits for its own Main turn cannot hold the tick that turn needs");

        String scheduler = commonRegionsSource("RegionScheduler.java");
        String boundary = section(scheduler, "public static void drainDeferredLifecycleTransitionsAtPostTickBoundary(",
                "static void repeatPostTickBoundary(MinecraftServer mcServer) {");
        int service = boundary.indexOf("servicePostTickBoundary(mcServer);");
        int fifo = boundary.indexOf("drainDeferredLifecycleFifo(mcServer);", service);
        assertTrue(service > 0 && fifo > service, "the boundary serves first, then runs the lifecycle FIFO");
        String repeat = section(scheduler, "static void repeatPostTickBoundary(MinecraftServer mcServer) {",
                "static boolean repeatingPostTickBoundary() {");
        int flagged = repeat.indexOf("boundaryRepeat = true;");
        int body = repeat.indexOf("servicePostTickBoundary(mcServer);", flagged);
        int cleared = repeat.indexOf("} finally {", body);
        assertTrue(flagged > 0 && body > flagged && cleared > body && repeat.indexOf("boundaryRepeat = false;", cleared) > cleared,
                "a repeated pass is marked as no tick for exactly its own duration");
        String services = section(scheduler, "static void servicePostTickBoundary(MinecraftServer mcServer) {",
                "private static void drainDeferredLifecycleFifo(");
        int guard = services.indexOf("requireDeferredLifecycleBoundary(mcServer);");
        int nether = services.indexOf("NetherPortalTransfers.serviceMain(mcServer);", guard);
        assertTrue(guard > 0 && nether > guard, "every repetition proves Main holds no fence, claim or tick phase");
        String topology = section(scheduler, "static void rebuildPendingTopologyWhileHeld(MinecraftServer mcServer) {",
                "private static void drainDeferredLifecycleFifo(");
        int topologyGuard = topology.indexOf("requireDeferredLifecycleBoundary(mcServer);");
        int levels = topology.indexOf("for (ServerLevel level : mcServer.getAllLevels())", topologyGuard);
        assertTrue(levels > topologyGuard, "held rebuilds run in level order, as the tick heads do");
        int pending = topology.indexOf("runtime != null && runtime.asyncActive && runtime.topologyRebuildPending()", levels);
        int rebuild = topology.indexOf("BirthClock.betweenTicks(runtime::rebuildIslandsIfDirty);", pending);
        assertTrue(topologyGuard > 0 && pending > topologyGuard && rebuild > pending,
                "the held rebuild runs only at the clean boundary, only for a pending async topology, "
                        + "and labels its newborn islands as born between two Main ticks");
        int named = topology.indexOf("mainCurrentLevel = level;", pending);
        int restored = topology.indexOf("mainCurrentLevel = previous;", rebuild);
        assertTrue(named > pending && rebuild > named && restored > rebuild
                        && topology.lastIndexOf("finally", restored) > rebuild,
                "the held rebuild names its level as the level Main works in, as onLevelTickStart does, "
                        + "and restores the previous one");
    }
}
