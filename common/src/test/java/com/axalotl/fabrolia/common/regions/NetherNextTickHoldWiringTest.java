package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import static com.axalotl.fabrolia.common.testsupport.TestSources.commonRegionsSource;
import static com.axalotl.fabrolia.common.testsupport.TestSources.commonSource;
import static com.axalotl.fabrolia.common.testsupport.TestSources.section;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Vanilla resolves a portal inside the entity's tick, so a slow destination stalls the server and
 * no game tick passes. Main holds its next tick while an accepted Nether cohort is queued, and keeps
 * serving the post-tick boundary inside that wait (world eater report, 2026-12-18).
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
        assertTrue(hold.contains("RegionScheduler.servicePostTickBoundary(current);"),
                "a waiting cohort can need a preparation turn or a parked coordinator's claim");
        String head = section(transfers, "private static boolean holdsWorld(Source source) {",
                "private static String holdForensics() {");
        assertTrue(head.contains("source.queue.acceptedHead()"), "only an accepted head holds; reading it acquires nothing");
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
    }
}
