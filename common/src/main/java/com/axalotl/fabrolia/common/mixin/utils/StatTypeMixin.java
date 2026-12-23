package com.axalotl.fabrolia.common.mixin.utils;

import net.minecraft.stats.Stat;
import net.minecraft.stats.StatType;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A statistic is created when a player first needs it, on the player's island. An objective finds it by identity, so
 * there may be only one per key. (The keys are registry entries; only the ids of the custom statistics have an
 * {@code equals}, and it means the same statistic.)
 */
@Mixin(StatType.class)
public abstract class StatTypeMixin<T> {

    @Mutable @Shadow @Final private Map<T, Stat<T>> map;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void fabrolia$shareStatistics(CallbackInfo ci) {
        this.map = new ConcurrentHashMap<>();
    }
}
