package com.axalotl.fabrolia.common.mixin.mobs.mind;

import com.axalotl.fabrolia.common.regions.MobTurn;
import net.minecraft.world.entity.ai.behavior.UseBonemeal;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(UseBonemeal.class)
abstract class UseBonemealMixin {
    @Inject(method = "tick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/npc/villager/Villager;getInventory()Lnet/minecraft/world/SimpleContainer;"))
    private void fabrolia$growCrop(CallbackInfo ci) {
        MobTurn.gate("bonemeal");
    }
}
