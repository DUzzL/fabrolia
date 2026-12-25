package com.axalotl.fabrolia.common.mixin.network;

import com.axalotl.fabrolia.common.regions.FabroliaConnectionEventLoop;
import com.axalotl.fabrolia.common.regions.FabroliaChunkForgetPublisher;
import com.axalotl.fabrolia.common.regions.FabroliaFullChunkPublisher;
import com.axalotl.fabrolia.common.regions.RegionalPlayerEntityTicksV2;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Ordered chunk publication surfaces on the packet listener. Island owners keep vanilla's
 * off-main {@code flush=true} in {@code send} so outbound packets are not gated on Main's
 * slower connection pass.
 */
@Mixin(ServerCommonPacketListenerImpl.class)
public abstract class ServerCommonPacketListenerPlayerTickFlushMixin
        implements FabroliaFullChunkPublisher, FabroliaChunkForgetPublisher {

    @Shadow @Final protected MinecraftServer server;
    @Shadow @Final protected Connection connection;

    /** Enqueues a receipt-gated batch (Start, snapshots, Finished) on the ordered EventLoop without waiting on
     *  writability. */
    @Override
    public void fabrolia$enqueueFullChunkBatch(FabroliaFullChunkPublisher.FullChunkBatchPublication publication) {
        if (!RegionalPlayerEntityTicksV2.isPhysicalServerThread(server)) {
            throw new IllegalStateException("full-chunk publication requires physical Main authority");
        }
        ServerCommonPacketListenerImpl self = (ServerCommonPacketListenerImpl) (Object) this;
        FabroliaFullChunkPublisher.PacketSender sender = self::send;
        ((FabroliaConnectionEventLoop) connection).fabrolia$enqueueEventLoopTask(() -> publication.runPublished(sender));
    }

    /** Enqueues Forget on the same EventLoop FIFO after releasing the Rec publication gate so it orders behind prior
     *  full batches. */
    @Override
    public void fabrolia$enqueueChunkForget(ClientboundForgetLevelChunkPacket packet) {
        ServerCommonPacketListenerImpl self = (ServerCommonPacketListenerImpl) (Object) this;
        FabroliaFullChunkPublisher.PublicationReceipt receipt = new FabroliaFullChunkPublisher.PublicationReceipt();
        receipt.publish(((FabroliaConnectionEventLoop) connection)::fabrolia$enqueueEventLoopTask, () -> self.send(packet));
    }
}
