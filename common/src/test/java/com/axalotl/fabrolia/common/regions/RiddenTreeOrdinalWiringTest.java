package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * FIX11 26.4 (diagnosis from GitHub pull request #4): a root visit whose tree carries a Main-owned
 * player keeps its place in the island's serial entity pass. Pins the dispatch order, the serial-pass
 * and coordinator checks before the park, the revalidation before the body, and the body's class
 * outside the player order.
 */
class RiddenTreeOrdinalWiringTest {
    @Test
    void orderedTurnRunsBeforeTheMainSyncQueueAndReturnsOnSuccess() throws Exception {
        String server = source("RegionizedServer.java");
        int route = server.indexOf("RegionScheduler.tryTickRiddenTreeInOrder(this, region, e)");
        int queue = server.indexOf("if (containsPlayerTick || ParallelProcessor.requiresMainThread(e))", route);
        assertTrue(route >= 0 && queue > route);
        String between = server.substring(route, queue).replaceAll("\\s+", " ");
        assertTrue(between.contains("{ return; }"));
        int guard = server.lastIndexOf("if (containsPlayerTick && !directPlayer && !ParallelProcessor.requiresMainThreadBesidesPlayers(e)", route);
        assertTrue(guard >= 0 && route - guard < 200);
        assertTrue(server.indexOf("RegionScheduler.queueMainSyncTick(e);", queue) > queue);
    }

    @Test
    void turnChecksTheSerialPassBeforeItParksAndRevalidatesBeforeTheBody() throws Exception {
        String scheduler = source("RegionScheduler.java");
        int start = scheduler.indexOf("static boolean tryTickRiddenTreeInOrder(");
        String route = scheduler.substring(start, scheduler.indexOf("public static boolean deferForeignPlayerPassenger", start));
        int serial = route.indexOf("!IslandEntityPhaseScope.owns(region)");
        int coordinator = route.indexOf("EnchantmentFunctionRouting.exclusiveCoordinatorIsland(runtime.level) != owner", serial);
        int park = route.indexOf("return IslandCommands.routeEntityOrdinal(", coordinator);
        int removed = route.indexOf("root.isRemoved() || root.level() != runtime.level || root.getVehicle() != null", park);
        int owner = route.indexOf("mainClaimOwnerOf(root) != owner || !root.getPassengers().equals(riders)", removed);
        int body = route.indexOf("ParallelProcessor.tickEntity(runtime.level, root, false)", owner);
        assertTrue(serial >= 0 && coordinator > serial && park > coordinator && removed > park
                && owner > removed && body > owner);
        assertTrue(route.indexOf("runPlayerTickWithMainClaim(root,", owner) > owner);
    }

    @Test
    void routedBodyIsClassedOutsideThePlayerOrderAndUsesTheSharedPark() throws Exception {
        String commands = source("IslandCommands.java");
        int start = commands.indexOf("static boolean routeEntityOrdinal(");
        int auth = commands.indexOf("EnchantmentFunctionRouting.exclusiveCoordinatorIsland(rs.level) != owner", start);
        int observes = commands.indexOf("inv.observesPlayers = 2;", auth);
        int moves = commands.indexOf("inv.movesPlayers = 2;", observes);
        int park = commands.indexOf("return routeAndPark(rs, owner, inv,", moves);
        int shared = commands.indexOf("private static boolean routeAndPark(", start);
        assertTrue(start >= 0 && auth > start && observes > auth && moves > observes && park > moves && shared > park);
    }

    @Test
    void defaultScopeIsEveryTree() throws Exception {
        String scheduler = source("RegionScheduler.java");
        assertTrue(scheduler.contains("System.getProperty(\"fabrolia.riddenOrder\", \"all\")"));
        assertEquals(1, count(scheduler, "static boolean tryTickRiddenTreeInOrder("));
    }

    private static int count(String text, String needle) {
        int n = 0;
        for (int i = text.indexOf(needle); i >= 0; i = text.indexOf(needle, i + 1)) n++;
        return n;
    }

    private static String source(String file) throws Exception {
        return Files.readString(Path.of("src/main/java/com/axalotl/fabrolia/common/regions", file));
    }
}
