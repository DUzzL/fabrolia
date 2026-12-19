package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.platform.MinecraftPlatform;
import org.junit.jupiter.api.Test;

import com.axalotl.fabrolia.common.testsupport.TestSources;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Audit A-12: Fabrolia's chunk sender keeps NeoForge's aux-light bundle and ChunkWatchEvent.Sent. */
final class NeoForgeChunkSendParityTest {

    @Test
    void vanillaPlatformFiresNothing() {
        MinecraftPlatform fabric = (source, node, level) -> false;
        assertFalse(fabric.firesChunkSent());
    }

    @Test
    void senderUsesTheLoaderPacketAndEvent() throws Exception {
        String delivery = TestSources.repoSource("common/src/main/java/com/axalotl/fabrolia/common/regions/ChunkDelivery.java");
        assertTrue(delivery.contains("this.packet = com.axalotl.fabrolia.common.platform.PlatformUtils.chunkPacket(chunk, packet);"),
                "the sealed packet is the loader's packet");
        int commit = delivery.indexOf("owner.batches++;");
        int queue = delivery.indexOf("owner.pendingChunkSent = preparedEvents;", commit);
        assertTrue(commit >= 0 && queue > commit, "events queue only for committed sends");
        int drain = delivery.indexOf("private static void fireChunkSentEvents(");
        int tryClaim = delivery.indexOf("IslandCommands.tryMainClaim(owner, \"chunk sent event\")", drain);
        int fire = delivery.indexOf("PlatformUtils.chunkSent(p, chunk, level, sent.entry().original);", tryClaim);
        int busy = delivery.indexOf("return;", fire);
        assertTrue(drain >= 0 && tryClaim > drain && fire > tryClaim && busy > fire,
                "the event fires under the owner's claim, never waiting for it");

        String neo = TestSources.repoSource("neoforge/src/main/java/com/axalotl/fabrolia/neoforge/platform/NeoForgeMinecraftPlatform.java");
        assertTrue(neo.contains("chunk.getAuxLightManager(chunk.getPos()).sendLightDataTo(packet)")
                && neo.contains("EventHooks.fireChunkSent(player, chunk, level)"));
    }
}
