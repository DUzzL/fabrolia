package com.axalotl.fabrolia.common.regions;

import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.world.level.chunk.LevelChunk;
import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * What the vanilla parts of one run of {@code PlayerChunkSender.sendNextChunks} work with. The run
 * exists for the code that the loader and other mods have in that method ({@link VanillaChunkSends}).
 */
public interface ChunkSendBody {
    /** Replaces vanilla's {@code collectChunksToSend}. */
    List<LevelChunk> chunks(float batchQuota);

    /** The packet that is already on its way; null: this run builds and sends vanilla's packets. */
    default @Nullable ClientboundLevelChunkWithLightPacket sentPacket() {
        return null;
    }
}
