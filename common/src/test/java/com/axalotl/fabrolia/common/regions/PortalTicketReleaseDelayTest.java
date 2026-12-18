package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import com.axalotl.fabrolia.common.testsupport.TestSources;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** Audit X-06: a closed preparation keeps its tickets one more Main tick, also across a held tick. */
final class PortalTicketReleaseDelayTest {

    @Test
    void activeReleaseWaitsOneFullBoundary() throws Exception {
        String text = TestSources.fabroliaSource("common/regions/NetherPortalPreparation.java");
        int service = text.indexOf("public static void serviceMain(MinecraftServer server)");
        int tickOnly = text.indexOf("if (!RegionScheduler.repeatingPostTickBoundary()) {", service);
        int releaseOld = text.indexOf("while ((released = RELEASE_AFTER_NEXT_TICK.poll()) != null) released.releaseTickets();", tickOnly);
        int delayNew = text.indexOf("while ((released = RELEASE.poll()) != null) RELEASE_AFTER_NEXT_TICK.add(released);", releaseOld);
        int quiescent = text.indexOf("public static void serviceQuiescent(MinecraftServer server)", service);
        assertTrue(service >= 0 && tickOnly > service && releaseOld > tickOnly && delayNew > releaseOld
                        && quiescent > delayNew,
                "release what closed one tick ago, then delay this boundary's closures; a pass repeated "
                        + "between two ticks (a held tick, the wait for the islands) is no tick and ages nothing");
        int retained = text.indexOf("private static Set<Request> retainedRequests()");
        assertTrue(text.indexOf("requests.addAll(RELEASE_AFTER_NEXT_TICK);", retained) > retained,
                "a stop still releases delayed tickets");
    }
}
