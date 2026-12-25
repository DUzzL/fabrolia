package com.axalotl.fabrolia.common.mixin.utils;

import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.RegionalPlayerEntityTicksV2;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Defers off-Main {@code placePortalTicket} calls to Main to avoid concurrent writes to the
 * destination's {@code TicketStorage} and monitor waits on {@code SimulationChunkTracker}.
 */
@Mixin(Entity.class)
public abstract class PortalTicketMixin {

    @Inject(method = "placePortalTicket", at = @At("HEAD"), cancellable = true)
    private void fabrolia$deferPortalTicket(BlockPos pos, CallbackInfo ci) {
        Entity self = (Entity) (Object) this;
        if (!(self.level() instanceof ServerLevel destination)) return;
        var server = destination.getServer();
        if (RegionalPlayerEntityTicksV2.isPhysicalServerThread(server)) {
            return;
        }
        ChunkPos chunk = ChunkPos.containing(pos);
        // Capture destination now; the entity may move or be removed before Main drains this.
        RegionScheduler.enqueueGlobalMainOnly(() -> destination.getChunkSource()
                .addTicketWithRadius(TicketType.PORTAL, chunk, 3));
        ci.cancel();
    }
}
