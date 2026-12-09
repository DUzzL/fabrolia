package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertTrue;

class PlayerMinecartOrdinalWiringTest {
    @Test
    void successfulOrdinalTurnDoesNotAlsoQueueAMainTick() throws Exception {
        String server = source("RegionizedServer.java");
        int route = server.indexOf("if (containsPlayerTick && RegionScheduler.tryTickPlayerMinecartInOrder");
        int queue = server.indexOf("if (containsPlayerTick || ParallelProcessor.requiresMainThread(e))", route);
        assertTrue(route >= 0 && queue > route);
        assertTrue(server.substring(route, queue).replaceAll("\\s+", " ")
                .endsWith("{ return; } "));
        assertTrue(server.indexOf("RegionScheduler.queueMainSyncTick(e);", queue) > queue);
    }

    @Test
    void cartTurnRequiresTheJoinedSerialPassAndDeclinesBeforeTheBodyIfGlobalWorkIsLive()
            throws Exception {
        String scheduler = source("RegionScheduler.java");
        int start = scheduler.indexOf("static boolean tryTickPlayerMinecartInOrder(");
        String route = scheduler.substring(start, scheduler.indexOf("public static boolean deferForeignPlayerPassenger", start));
        int serial = route.indexOf("!IslandEntityPhaseScope.owns(region)");
        int park = route.indexOf("return IslandCommands.routeEntityOrdinal(", serial);
        int join = route.indexOf("if (levelRuntime.globalPreEntityWorkPending) return false;", park);
        int body = route.indexOf("tickMainSyncRoot(runtime.level, cart, false);", join);
        assertTrue(serial >= 0 && park > serial && join > park && body > join);

        String commands = source("IslandCommands.java");
        int ordinal = commands.indexOf("static boolean routeEntityOrdinal(");
        int auth = commands.indexOf("exclusiveCoordinatorIsland(rs.level) != owner", ordinal);
        int submit = commands.indexOf("return routeAndPark(", auth);
        int shared = commands.indexOf("private static boolean routeAndPark(", ordinal);
        assertTrue(ordinal >= 0 && auth > ordinal && submit > auth && shared > submit);
    }

    private static String source(String file) throws Exception {
        return Files.readString(Path.of("src/main/java/com/axalotl/fabrolia/common/regions", file));
    }
}
