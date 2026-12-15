package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import com.axalotl.fabrolia.common.testsupport.TestSources;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** Loader persistence coverage; the loader modules are outside common's test classpath. */
class IslandEntityPhaseModeTest {

    @Test
    void fabricAndNeoForgePersistTheMode() throws Exception {
        String fabric = TestSources.repoSourceOrSkip("fabric/src/main/java/com/axalotl/fabrolia/fabric/config/FabroliaConfig.java");
        assertTrue(fabric.contains("bool(\"islandEntityParallel\""));
        assertTrue(fabric.contains("() -> islandEntityParallel, v -> islandEntityParallel = v"));

        String neoForge = TestSources.repoSourceOrSkip("neoforge/src/main/java/com/axalotl/fabrolia/neoforge/config/FabroliaConfig.java");
        assertTrue(neoForge.contains("ModConfigSpec.BooleanValue islandEntityParallel"));
        assertTrue(neoForge.contains("define(\"islandEntityParallel\""));
        assertTrue(neoForge.contains("FabroliaConfig.islandEntityParallel = islandEntityParallel.get()"));
        assertTrue(neoForge.contains("islandEntityParallel.set(com.axalotl.fabrolia.common.config.FabroliaConfig.islandEntityParallel)"));
    }

    @Test
    void noCallbackLendsTheCoordinatorsClaimsBetweenDispatchAndItsJoin() throws Exception {
        String unit = TestSources.repoSourceOrSkip("common/src/main/java/com/axalotl/fabrolia/common/regions/IslandTickUnit.java");
        int start = unit.indexOf("me.islandDispatchInFlight = true;");
        int dispatch = unit.indexOf("rs.dispatchEntityPhase(d, members);", start);
        int suspend = unit.indexOf("suspendAtBarrier(me, new BarrierJoin(", dispatch);
        int barrier = unit.indexOf("awaitEntityBarrier(rs, island, d, members, barrier);", suspend);
        int end = unit.indexOf("me.islandDispatchInFlight = previousDispatch;", barrier);
        int serial = unit.indexOf("runAfterBarrier(me, d, parallelCalculations);", end);
        assertTrue(start > 0 && dispatch > start && suspend > dispatch && barrier > suspend
                        && end > barrier && serial > end,
                "the dispatch flag spans dispatch publication to the exact join on the inline path");
        int suspendBody = unit.indexOf("private void suspendAtBarrier(");
        int resumeBody = unit.indexOf("private void resumeAfterBarrier(", suspendBody);
        assertTrue(suspendBody > 0 && resumeBody > suspendBody
                        && unit.substring(suspendBody, resumeBody).contains("island.suspendClaimHolder();"),
                "a unit suspended at its barrier has no physical claim holder, so no fence can borrow it");
    }
}
