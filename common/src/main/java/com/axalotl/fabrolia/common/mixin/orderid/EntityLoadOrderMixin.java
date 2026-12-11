package com.axalotl.fabrolia.common.mixin.orderid;

import com.axalotl.fabrolia.common.regions.OrderIds;
import com.axalotl.fabrolia.common.regions.RegionWorkerThread;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntitySpawnRequest;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(EntityType.class)
abstract class EntityLoadOrderMixin {
    @WrapMethod(method = "create(Lnet/minecraft/world/level/Level;Lnet/minecraft/world/entity/EntitySpawnRequest;)Lnet/minecraft/world/entity/Entity;")
    private Entity fabrolia$excludeLoadedEntities(Level level, EntitySpawnRequest request,
                                                  Operation<Entity> original) {
        if (request.reason() != EntitySpawnReason.LOAD
                || !(Thread.currentThread() instanceof RegionWorkerThread)) {
            return original.call(level, request);
        }
        boolean previous = OrderIds.enterLoad();
        try {
            return original.call(level, request);
        } finally {
            OrderIds.leaveLoad(previous);
        }
    }
}
