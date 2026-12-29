package com.axalotl.fabrolia.common.mixin.mobs.mind;

import com.axalotl.fabrolia.common.regions.MobTurn;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.behavior.GoAndGiveItemsToTarget;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(GoAndGiveItemsToTarget.class)
abstract class AllayDeliveryMixin {
    @Shadow protected abstract boolean canStillUse(ServerLevel level, LivingEntity actor, long time);
    @Shadow protected abstract void tick(ServerLevel level, LivingEntity actor, long time);

    // The throw and its cooldown must use the same live target. A note block may have disappeared.
    @Inject(method = "tick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/ai/behavior/GoAndGiveItemsToTarget$ItemThrower;throwItem(Lnet/minecraft/server/level/ServerLevel;Ljava/lang/Object;Lnet/minecraft/world/phys/Vec3;)V"), cancellable = true)
    private void fabrolia$deliver(ServerLevel level, LivingEntity actor, long time, CallbackInfo ci) {
        if (!MobTurn.gate("delivery")) return;
        if (actor.isAlive() && canStillUse(level, actor, time)) tick(level, actor, time);
        ci.cancel();
    }
}
