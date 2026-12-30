package com.axalotl.fabrolia.common.mixin.mobs.mind;

import com.axalotl.fabrolia.common.regions.MobMemories;
import com.axalotl.fabrolia.common.regions.MobTurn;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.Brain;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LivingEntity.class)
abstract class LivingMindMixin implements MobTurn.Publication {
    @Shadow protected Brain<?> brain;
    @Unique private MobMemories fabrolia$mindAtCut;

    // Bind even entities outside the current wave: they can receive a walk target or an alarm.
    @Inject(method = {"<init>", "lambda$readAdditionalSaveData$1"}, at = @At("RETURN"))
    private void fabrolia$bindMind(CallbackInfo ci) {
        ((MobMemories) brain).fabrolia$bindMind((LivingEntity) (Object) this);
    }

    @Inject(method = "stopSleeping", at = @At("HEAD"))
    private void fabrolia$wake(CallbackInfo ci) {
        MobTurn.gate("leave bed");
    }

    @Override
    public void fabrolia$publishMind() {
        fabrolia$mindAtCut = (MobMemories) brain;
        fabrolia$mindAtCut.fabrolia$publishSlots();
    }

    @Override
    public void fabrolia$clearMind() {
        // Gaining a profession can replace the brain in the ordered finish.
        if (fabrolia$mindAtCut != null) {
            fabrolia$mindAtCut.fabrolia$clearSlots();
            fabrolia$mindAtCut = null;
        }
    }
}
