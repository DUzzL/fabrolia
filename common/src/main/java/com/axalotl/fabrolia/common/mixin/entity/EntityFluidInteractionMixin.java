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
 * An entity's fluid trackers are read by other entities' ticks. Vanilla
 * {@code TargetingConditions#test} runs the selector before the range check, so a
 * Drowned's {@code okTarget} calls {@code isInWater()} on every player of the level,
 * including far players whose own island tick rebuilds this list at the same time
 * ({@code removeIf} + {@code add} in {@code update}). On an ArrayList that read
 * throws ConcurrentModificationException or sees a null slot (owner crashes
 * 2026-12-17 to 2026-12-19, 3.3.0). A copy-on-write list gives every reader a
 * consistent array. The owner thread's results, order and iteration are unchanged;
 * a copy is made only when a tracker is added or removed (entering or leaving a
 * fluid). Vanilla and NeoForge use only iterator(), removeIf, add and isEmpty on it.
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
