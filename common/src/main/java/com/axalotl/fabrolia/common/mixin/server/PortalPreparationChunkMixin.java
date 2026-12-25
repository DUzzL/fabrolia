package com.axalotl.fabrolia.common.mixin.server;

import com.axalotl.fabrolia.common.regions.NetherPortalPreparation;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkResult;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.Ticket;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.TicketStorage;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.gen.Invoker;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import java.util.concurrent.CompletableFuture;

@Mixin(value = ServerChunkCache.class, priority = 500)
public abstract class PortalPreparationChunkMixin implements NetherPortalPreparation.ChunkAccessBridge {
    @Shadow @Final private TicketStorage ticketStorage;
    @Shadow @Final private ServerLevel level;

    @Override
    public void fabrolia$removePortalTicket(Ticket ticket, ChunkPos chunk) {
        this.ticketStorage.removeTicket(ticket, chunk);
    }

    @Invoker("getVisibleChunkIfPresent")
    public abstract ChunkHolder fabrolia$portalHolder(long key);

    @Override
    public ChunkAccess fabrolia$portalChunkNow(int x, int z, ChunkStatus status) {
        ChunkHolder holder = this.fabrolia$portalHolder(ChunkPos.pack(x, z));
        return holder == null ? null : holder.getChunkIfPresent(status);
    }

    @Override
    @Invoker("getChunkFutureMainThread")
    public abstract CompletableFuture<ChunkResult<ChunkAccess>> fabrolia$portalChunkFuture(
            int x, int z, ChunkStatus status, boolean load);

    /**
     * Runs before every other {@code getChunk} HEAD callback (order 900, priority 500) so
     * portal read/generation scopes route this thread's chunk reads. Outside any scope, costs
     * only one shared read.
     */
    @Inject(method = "getChunk(IILnet/minecraft/world/level/chunk/status/ChunkStatus;Z)Lnet/minecraft/world/level/chunk/ChunkAccess;",
            at = @At("HEAD"), cancellable = true, order = 900)
    private void fabrolia$ownedPortalRead(int x, int z, ChunkStatus status, boolean load,
                                         CallbackInfoReturnable<ChunkAccess> cir) {
        if (!NetherPortalPreparation.chunkScopesOpen()) return;
        if (NetherPortalPreparation.readScopeActive()) {
            cir.setReturnValue(NetherPortalPreparation.readChunk(this.level, x, z, status, load));
            return;
        }
        NetherPortalPreparation.retainGenerationChunk(this.level, x, z, status, load);
    }
}
