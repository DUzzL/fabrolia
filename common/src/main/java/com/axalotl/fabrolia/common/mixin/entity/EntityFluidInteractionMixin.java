package com.axalotl.fabrolia.common.mixin.entity;

import net.minecraft.world.entity.EntityFluidInteraction;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Cross-island readers (e.g. Drowned targeting via {@code isInWater()}) iterate {@code fluidTrackers}
 * while the owner's tick updates it ({@code removeIf}/{@code add}). CopyOnWriteArrayList prevents
 * concurrent modification and torn reads while preserving vanilla's iteration order.
 */
@Mixin(EntityFluidInteraction.class)
public abstract class EntityFluidInteractionMixin {

    @Shadow
    @Final
    @Mutable
    private List<?> fluidTrackers;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void fabrolia$copyOnWriteTrackers(CallbackInfo ci) {
        this.fluidTrackers = new CopyOnWriteArrayList<>(this.fluidTrackers);
    }
}
