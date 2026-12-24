package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import com.axalotl.fabrolia.common.testsupport.TestSources;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Saves and function runs that a mod starts on its own thread (a backup scheduler, a chat bridge,
 * a web panel) must not take island claims or the all-island fence there: those spins pump the
 * server thread's routed batch, and a routed body entered from another thread stops the server.
 * Each wrapper hands such a call to the server thread before it takes anything.
 */
class ForeignThreadHandoffWiringTest {

    private static void assertHandsOverFirst(String file, String handler, String firstClaim) throws Exception {
        String src = TestSources.commonSource(file);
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
}
