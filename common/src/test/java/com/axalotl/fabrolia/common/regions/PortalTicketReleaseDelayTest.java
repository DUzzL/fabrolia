package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import com.axalotl.fabrolia.common.testsupport.TestSources;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** Audit X-06: a closed preparation keeps its tickets one more Main tick. */
final class PortalTicketReleaseDelayTest {

    @Test
    void activeReleaseWaitsOneFullBoundary() throws Exception {
        String text = TestSources.fabroliaSource("common/regions/NetherPortalPreparation.java");
        int service = text.indexOf("public static void serviceMain(MinecraftServer server)");
        int releaseOld = text.indexOf("while ((released = RELEASE_AFTER_NEXT_TICK.poll()) != null) released.releaseTickets();", service);
        int delayNew = text.indexOf("while ((released = RELEASE.poll()) != null) RELEASE_AFTER_NEXT_TICK.add(released);", releaseOld);
        assertTrue(service >= 0 && releaseOld > service && delayNew > releaseOld,
                "release what closed one boundary ago, then delay this boundary's closures");
        int retained = text.indexOf("private static Set<Request> retainedRequests()");
        assertTrue(text.indexOf("requests.addAll(RELEASE_AFTER_NEXT_TICK);", retained) > retained,
                "a stop still releases delayed tickets");
    }
}
