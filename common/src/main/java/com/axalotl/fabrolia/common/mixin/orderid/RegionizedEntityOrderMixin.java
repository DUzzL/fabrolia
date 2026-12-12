package com.axalotl.fabrolia.common.mixin.orderid;

import com.axalotl.fabrolia.common.regions.OrderIds;
import com.axalotl.fabrolia.common.regions.Region;
import com.axalotl.fabrolia.common.regions.RegionizedServer;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import java.util.function.LongPredicate;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.TickRateManager;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;

@Mixin(value = RegionizedServer.class, remap = false)
abstract class RegionizedEntityOrderMixin {
    @WrapOperation(method = {"tickIslandEntitiesInVanillaOrder", "tickOwned"}, at = @At(value = "INVOKE",
            target = "Lcom/axalotl/fabrolia/common/regions/RegionizedServer;tickOne(Lcom/axalotl/fabrolia/common/regions/Region;Lnet/minecraft/world/entity/Entity;Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/TickRateManager;Ljava/util/function/LongPredicate;Lcom/axalotl/fabrolia/common/regions/EntityChunkGate;Ljava/lang/Object;)V"),
            require = 2, allow = 2)
    private void fabrolia$entityTickSource(RegionizedServer server, Region region, Entity entity, ServerLevel level,
            TickRateManager tickRate, LongPredicate distance, @Coerce Object gate, Object cut, Operation<Void> original) {
        long previous = OrderIds.enterSource(((OrderIds.EntityAccess) entity).fabrolia$entityTickOrder());
        try {
            original.call(server, region, entity, level, tickRate, distance, gate, cut);
        } finally {
            OrderIds.leaveSource(previous);
        }
    }
}
