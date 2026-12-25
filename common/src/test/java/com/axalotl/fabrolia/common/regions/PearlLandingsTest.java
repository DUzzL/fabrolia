package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.testsupport.TestSources;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A pearl that landed in the tick in which its owner left was used up, and the owner stood at the old place. */
class PearlLandingsTest {
    @Test
    void aLogoutRunsTheOpenLandingsInOrderAndTheirTasksDoNothingLater() {
        PearlLandings landings = new PearlLandings();
        List<String> ran = new ArrayList<>();
        Runnable first = landings.handOver(() -> ran.add("first"));
        Runnable second = landings.handOver(() -> ran.add("second"));
        Runnable third = landings.handOver(() -> ran.add("third"));
        first.run();
        landings.settle();
        assertEquals(List.of("first", "second", "third"), ran);
        second.run();
        third.run();
        landings.settle();
        assertEquals(3, ran.size(), "Main's queue still holds the tasks");
    }

    @Test
    void aLandingThatFailsIsNotOpenAnyMore() {
        PearlLandings landings = new PearlLandings();
        landings.handOver(() -> { throw new IllegalStateException("a mod's landing hook"); });
        assertThrows(IllegalStateException.class, landings::settle);
        landings.settle();
    }

    @Test
    void theLogoutSettlesUnderItsFenceAndOnlyTheIslandAsksForTheConnection() throws Exception {
        String a5 = TestSources.commonRegionsSource("AsyncIslandPlayerTicks.java");
        int begin = a5.indexOf("private static MainDisconnectScope beginPhysicalMainDisconnect(");
        int fence = a5.indexOf("IslandCommands.quiesceAllExcept(null)", begin);
        int settle = a5.indexOf("fabrolia$pearlLandings().settle();", fence);
        int pending = a5.indexOf("state.mainDisconnectPending = true;", settle);
        assertTrue(begin > 0 && fence > begin && settle > fence && pending > settle,
                "no island can hand over another landing, and the player is still a normal one");

        String departure = TestSources.commonRegionsSource("ReconfigurationDeparture.java");
        settle = departure.indexOf("fabrolia$pearlLandings().settle();", departure.indexOf("IslandCommands.quiesceAllExcept(null)"));
        assertTrue(settle > 0 && departure.indexOf("failure = runBody(", settle) > settle, "before the switch");
        String list = TestSources.commonSource("mixin/server/PlayerListMixin.java");
        fence = list.indexOf("IslandCommands.quiesceAllExcept(null)", list.indexOf("private void fabrolia$removeOnMain("));
        settle = list.indexOf(".fabrolia$pearlLandings().settle();", fence);
        int remove = list.indexOf("fabrolia$removeSettled(player, original);", settle);
        assertTrue(fence > 0 && settle > fence && remove > settle && list.indexOf("releaseAllExcept(", remove) > remove,
                "one fence from the landings to the save");

        String pearl = TestSources.commonSource("mixin/entity/ThrownEnderpearlMixin.java");
        int body = pearl.indexOf("Runnable mainContinuation");
        int enqueue = pearl.indexOf("fabrolia$pearlLandings().handOver(mainContinuation)", body);
        assertTrue(body > 0 && enqueue > body);
        String continuation = pearl.substring(body, enqueue);
        assertFalse(continuation.contains("isAcceptingMessages"), "vanilla asked once, at the hit");
        assertTrue(continuation.contains("|| player.isRemoved()"));
    }
}
