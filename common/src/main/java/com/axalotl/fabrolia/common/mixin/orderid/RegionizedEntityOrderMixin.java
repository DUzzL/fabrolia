package com.axalotl.fabrolia.common.mixin.orderid;

import com.axalotl.fabrolia.common.regions.OrderIds;
import com.axalotl.fabrolia.common.regions.Region;
import com.axalotl.fabrolia.common.regions.RegionizedServer;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.TickRateManager;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(value = RegionizedServer.class, remap = false)
abstract class RegionizedEntityOrderMixin {
    @WrapOperation(method = "tickIslandEntitiesInVanillaOrder", at = @At(value = "INVOKE",
            target = "Lcom/axalotl/fabrolia/common/regions/RegionizedServer;tickOne(Lcom/axalotl/fabrolia/common/regions/Region;Lnet/minecraft/world/entity/Entity;Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/TickRateManager;Lnet/minecraft/server/level/DistanceManager;Lit/unimi/dsi/fastutil/longs/Long2ByteOpenHashMap;)V"),
            require = 1, allow = 1)
    private void fabrolia$entityTickSource(RegionizedServer server, Region region, Entity entity, ServerLevel level,
            TickRateManager tickRate, DistanceManager distance, Long2ByteOpenHashMap gate, Operation<Void> original) {
        long previous = OrderIds.enterSource(((OrderIds.EntityAccess) entity).fabrolia$entityTickOrder());
        try {
            original.call(server, region, entity, level, tickRate, distance, gate);
        } finally {
            OrderIds.leaveSource(previous);
        }
    }
}
