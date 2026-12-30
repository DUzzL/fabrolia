package com.axalotl.fabrolia.common.mixin.mobs.mind;

import com.axalotl.fabrolia.common.regions.CopperContainerFootprint;
import com.axalotl.fabrolia.common.regions.MobTurn;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.entity.ai.behavior.TransportItemsBetweenContainers.TransportItemTarget;
import net.minecraft.world.entity.animal.golem.CopperGolem;
import net.minecraft.world.entity.animal.golem.CopperGolemAi;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(CopperGolemAi.class)
abstract class CopperChestMixin {
    @WrapOperation(method = "lambda$onTravelling$0", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/animal/golem/CopperGolem;clearOpenedChestPos()V"))
    private static void fabrolia$leave(CopperGolem actor, Operation<Void> original) {
        if (MobTurn.active()) {
            if (((CopperContainerFootprint.OpenChest) actor).fabrolia$openCopperContainerPos() == null) return;
            MobTurn.gate("copper leave");
        }
        original.call(actor);
    }

    @Inject(method = "lambda$onReachedTargetInteraction$0", require = 2, at = {
            @At(value = "INVOKE", target = "Lnet/minecraft/world/Container;startOpen(Lnet/minecraft/world/entity/ContainerUser;)V"),
            @At(value = "INVOKE", target = "Lnet/minecraft/world/Container;getEntitiesWithContainerOpen()Ljava/util/List;")},
            cancellable = true)
    private static void fabrolia$accessChest(CallbackInfo ci, @Local(argsOnly = true) PathfinderMob body,
            @Local(argsOnly = true) TransportItemTarget target) {
        MobTurn.gate("copper chest");
        if (!body.isAlive() || target.blockEntity() != body.level().getBlockEntity(target.pos())) ci.cancel();
    }
}
