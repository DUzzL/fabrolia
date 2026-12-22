package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.platform.MinecraftPlatform;
import org.junit.jupiter.api.Test;

import com.axalotl.fabrolia.common.testsupport.TestSources;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Audit A-12: Fabrolia's chunk sender keeps NeoForge's aux-light bundle, and has NeoForge's own
 * sendChunk run for ChunkWatchEvent.Sent ({@link VanillaChunkSendsTest}).
 */
final class NeoForgeChunkSendParityTest {

    @Test
    void vanillaPlatformFiresNothing() {
        MinecraftPlatform fabric = new MinecraftPlatform() {};
        assertFalse(fabric.firesChunkSent());
    }

    @Test
    void senderUsesTheLoaderPacketAndItsSendChunk() throws Exception {
        String delivery = TestSources.repoSource("common/src/main/java/com/axalotl/fabrolia/common/regions/ChunkDelivery.java");
        assertTrue(delivery.contains("this.packet = com.axalotl.fabrolia.common.platform.PlatformUtils.chunkPacket(chunk, packet);"),
                "the sealed packet is the loader's packet");
        int offered = delivery.indexOf("finishPublicationOnMain(admitPublication(player));");
        int queue = delivery.indexOf("owner.pendingChunkSent.add(new VanillaChunkSends.SentChunk(", offered);
        assertTrue(offered >= 0 && queue > offered, "what follows a chunk is queued behind its batch");
        String hooks = TestSources.repoSource("common/src/main/java/com/axalotl/fabrolia/common/regions/ChunkSendHooks.java");
        assertTrue(hooks.contains("return PlatformUtils.firesChunkSent() || "));

        String neo = TestSources.repoSource("neoforge/src/main/java/com/axalotl/fabrolia/neoforge/platform/NeoForgeMinecraftPlatform.java");
        assertTrue(neo.contains("chunk.getAuxLightManager(chunk.getPos()).sendLightDataTo(packet)")
                && neo.contains("public boolean firesChunkSent() {\n        return true;"));
    }
}
