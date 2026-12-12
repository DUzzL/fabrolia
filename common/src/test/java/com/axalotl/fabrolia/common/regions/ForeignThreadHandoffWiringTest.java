package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Saves and function runs that a mod starts on its own thread (a backup scheduler, a chat bridge,
 * a web panel) must not take island claims or the all-island fence there: those spins pump the
 * server thread's routed batch, and a routed body entered from another thread stops the server.
 * Each wrapper hands such a call to the server thread before it takes anything.
 */
class ForeignThreadHandoffWiringTest {

    private static String source(String path) throws Exception {
        return Files.readString(Path.of("src/main/java/com/axalotl/fabrolia/common/" + path));
    }

    private static void assertHandsOverFirst(String file, String handler, String firstClaim) throws Exception {
        String src = source(file);
        int start = src.indexOf(handler);
        assertTrue(start >= 0, handler + " exists in " + file);
        String body = src.substring(start);
        int foreign = body.indexOf("ForeignThreadHandoff.isForeign(");
        int claim = body.indexOf(firstClaim);
        assertTrue(foreign >= 0 && claim >= 0 && foreign < claim,
                handler + " hands a foreign thread to the server thread before " + firstClaim);
        String branch = body.substring(foreign, claim);
        assertTrue(branch.contains("ForeignThreadHandoff.runOnMain(") || branch.contains("ForeignThreadHandoff.callOnMain("),
                handler + " runs the call on the server thread");
        assertTrue(branch.contains("return"), handler + " does not run the body a second time on the foreign thread");
    }

    @Test
    void everySaveAndFunctionEntryHandsAForeignThreadOverBeforeItsClaims() throws Exception {
        assertHandsOverFirst("mixin/server/MinecraftServerMixin.java",
                "fabrolia$quiesceIslandsForServerSave(", "IslandCommands.quiesceAllExcept(null)");
        assertHandsOverFirst("mixin/world/ServerLevelMixin.java",
                "fabrolia$quiesceIslandsForLevelSave(", "RegionScheduler.forLevel(");
        assertHandsOverFirst("mixin/server/ServerChunkCacheMixin.java",
                "fabrolia$quiesceIslandsForSave(", "RegionScheduler.forLevel(");
        assertHandsOverFirst("mixin/commands/ServerFunctionManagerMixin.java",
                "fabrolia$fenceFunction(", "Thread.currentThread() instanceof RegionWorkerThread");
    }

    @Test
    void onlyThreadsOutsideTheServerAndItsWorkersAreForeignAndTheyWaitBounded() throws Exception {
        String src = source("regions/ForeignThreadHandoff.java");
        String isForeign = src.substring(src.indexOf("public static boolean isForeign("),
                src.indexOf("public static <T> T callOnMain("));
        assertTrue(isForeign.contains("RegionScheduler.isActive()") && isForeign.contains("server.isRunning()"),
                "nothing is handed over while islands are off or the server starts or stops");
        assertTrue(isForeign.contains("instanceof RegionWorkerThread")
                        && isForeign.contains("RegionalPlayerEntityTicksV2.isPhysicalServerThread(server)"),
                "region workers and the server thread keep their own rules");
        String call = src.substring(src.indexOf("public static <T> T callOnMain("));
        assertTrue(call.contains("server.submit(body)") && call.contains("done.get(WAIT_SECONDS, TimeUnit.SECONDS)"),
                "the caller waits, bounded, for the server thread");
        assertTrue(call.contains("catch (ExecutionException failed)") && call.contains("throw re;"),
                "a failure of the body reaches the caller as in vanilla");
    }
}
