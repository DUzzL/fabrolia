package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import com.axalotl.fabrolia.common.testsupport.TestSources;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Audit A-11: the chunk sender's escalation never waits for a running island unit. */
final class ChunkSendEscalationTest {

    @Test
    void escalationTakesTheClaimOnlyWithoutWaiting() throws Exception {
        String text = TestSources.fabroliaSource("common/regions/ChunkDelivery.java");
        int escalate = text.indexOf("IslandCommands.tryMainClaim(island, \"chunk-send escalation\")");
        int build = text.indexOf("new ClientboundLevelChunkWithLightPacket(live,", escalate);
        int lease = text.indexOf("island.pendingChunkSnapshots.add(key);", build);
        assertTrue(escalate >= 0 && build > escalate && lease > build,
                "a busy island falls through to the normal lease");
        assertFalse(text.contains("IslandCommands.mainClaimScoped(island)"), "no spinning claim in the sender");
    }
}
