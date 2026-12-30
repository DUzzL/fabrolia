package com.axalotl.fabrolia.common.mixin.mobs.mind;

import com.axalotl.fabrolia.common.regions.MobTurn;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.world.Container;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.entity.ai.behavior.TransportItemsBetweenContainers;
import net.minecraft.world.entity.ai.behavior.TransportItemsBetweenContainers.TransportItemTarget;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(TransportItemsBetweenContainers.class)
abstract class CopperTransferMixin {
    @Shadow protected abstract boolean targetHasNotChanged(Level level, TransportItemTarget target);
    @Shadow protected abstract boolean isAnotherMobInteractingWithTarget(TransportItemTarget target, Level level);
    @Shadow protected abstract void startQueuing(PathfinderMob body);

    // A queue poll only reads frozen openers. Repeat it live when the golem actually reaches the chest.
    @Inject(method = "startOnReachedTargetInteraction", at = @At("HEAD"), cancellable = true)
    private void fabrolia$queue(TransportItemTarget target, Level level, PathfinderMob body, CallbackInfo ci) {
        if (!MobTurn.gate("copper arrival")) return;
        if (!body.isAlive()) ci.cancel();
        else if (targetHasNotChanged(level, target) && isAnotherMobInteractingWithTarget(target, level)) {
            startQueuing(body);
            ci.cancel();
        }
    }

    // The record retains the old block entity. Do not transfer stacks from a replaced container.
    @WrapOperation(method = {"startOnReachedTargetInteraction", "onReachedTarget"}, require = 2,
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/ai/behavior/TransportItemsBetweenContainers$TransportItemTarget;getBlockEntityContainer(Lnet/minecraft/world/level/Level;)Lnet/minecraft/world/Container;"))
    private Container fabrolia$inspectContainer(TransportItemTarget target, Level level, Operation<Container> original,
            @Local(argsOnly = true) PathfinderMob body) {
        MobTurn.gate("copper transfer");
        return body.isAlive() && targetHasNotChanged(level, target) ? original.call(target, level) : null;
    }
}
