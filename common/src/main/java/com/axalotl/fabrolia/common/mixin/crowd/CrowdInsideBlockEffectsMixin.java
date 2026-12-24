package com.axalotl.fabrolia.common.mixin.crowd;

import com.axalotl.fabrolia.common.regions.crowd.CrowdPhase;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.InsideBlockEffectApplier;
import net.minecraft.world.entity.InsideBlockEffectType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.Consumer;

@Mixin(InsideBlockEffectApplier.StepBasedCollector.class)
abstract class CrowdInsideBlockEffectsMixin {
    @Unique private boolean fabrolia$pendingBlockEffects;

    @Inject(method = "apply", at = @At("HEAD"))
    private void fabrolia$markEffect(InsideBlockEffectType type, CallbackInfo ci) {
        fabrolia$pendingBlockEffects = true;
    }

    @Inject(method = {"runBefore", "runAfter"}, at = @At("HEAD"))
    private void fabrolia$markCallback(InsideBlockEffectType type, Consumer<Entity> callback, CallbackInfo ci) {
        fabrolia$pendingBlockEffects = true;
    }

    @WrapMethod(method = "applyAndClear")
    private void fabrolia$applyEffects(Entity entity, Operation<Void> original) {
        // By now the virtual block/fluids' collection phase has returned. Delayed
        // callbacks, such as powder-snow melting, may mutate the world themselves.
        boolean pending = fabrolia$pendingBlockEffects;
        fabrolia$pendingBlockEffects = false;
        if (pending && CrowdPhase.active() && !CrowdPhase.inExclusive()) {
            CrowdPhase.runOnCoordinator(() -> original.call(entity));
        } else {
            original.call(entity);
        }
    }
}
