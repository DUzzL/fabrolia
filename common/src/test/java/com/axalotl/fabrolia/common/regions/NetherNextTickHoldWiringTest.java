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
        int gate = wait.indexOf("BooleanSupplier nextTick = () -> done.getAsBoolean() && !NetherPortalTransfers.holdsNextTick(server);");
        int call = wait.indexOf("original.call(server, nextTick)", gate);
        assertTrue(gate > 0 && call > gate,
                "vanilla's next-tick condition is checked first; only then may a queued cohort hold the tick");
    }

    @Test
    void theHoldServesThePostTickBoundaryAndOnlyAcceptedHeads() throws Exception {
        String transfers = commonRegionsSource("NetherPortalTransfers.java");
        String hold = section(transfers, "public static boolean holdsNextTick(MinecraftServer current) {",
                "private static void endHold() {");
        assertTrue(hold.contains("!current.isRunning()"), "a stopping server is never held");
        int served = hold.indexOf("RegionScheduler.servicePostTickBoundary(current);");
        int rebuilt = hold.indexOf("RegionScheduler.rebuildPendingTopologyWhileHeld(current);", served);
        assertTrue(served > 0 && rebuilt > served,
                "a waiting cohort can need a preparation turn, a parked coordinator's claim, and then "
                        + "the rebuild that adopts its freshly loaded destination into an island");
        int bound = hold.indexOf("now - holdSince >= HOLD_RELEASE_NANOS");
        int released = hold.indexOf("releaseHeldHeads();", bound);
        assertTrue(bound > 0 && released > bound, "a hold is bounded: its heads stop holding, the world runs on");
        String head = section(transfers, "private static boolean holdsWorld(Source source) {",
                "private static void releaseHeldHeads() {");
        assertTrue(head.contains("source.queue.acceptedHead()"), "only an accepted head holds; reading it acquires nothing");
        assertTrue(head.contains("head.getFirst().holdReleased"), "a released head never holds again");
        assertTrue(head.contains("players.waitsForPlayers()"),
                "a head whose player waits for its own Main turn cannot hold the tick that turn needs");

        String scheduler = commonRegionsSource("RegionScheduler.java");
        String boundary = section(scheduler, "public static void drainDeferredLifecycleTransitionsAtPostTickBoundary(",
                "static void servicePostTickBoundary(MinecraftServer mcServer) {");
        int service = boundary.indexOf("servicePostTickBoundary(mcServer);");
        int fifo = boundary.indexOf("drainDeferredLifecycleFifo(mcServer);", service);
        assertTrue(service > 0 && fifo > service, "the boundary serves first, then runs the lifecycle FIFO");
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
    }
}
