package com.axalotl.fabrolia.common.mixin.network;

import com.axalotl.fabrolia.common.regions.FabroliaChunkPacketData;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(ClientboundLevelChunkPacketData.class)
public abstract class ClientboundLevelChunkPacketDataMixin implements FabroliaChunkPacketData {
    @Shadow @Final private byte[] buffer;

    @Override
    public int fabrolia$sectionPayloadBytes() {
        return buffer.length;
    }
}
