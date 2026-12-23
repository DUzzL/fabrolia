package com.axalotl.fabrolia.common.mixin.utils;

import net.minecraft.world.scores.criteria.ObjectiveCriteria;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Every new statistic ({@link StatTypeMixin}) enters this map by its name, from whichever island creates it. */
@Mixin(ObjectiveCriteria.class)
public abstract class ObjectiveCriteriaMixin {

    @Mutable @Shadow @Final private static Map<String, ObjectiveCriteria> CRITERIA_CACHE;

    @Inject(method = "<clinit>", at = @At("RETURN"))
    private static void fabrolia$shareCriteria(CallbackInfo ci) {
        CRITERIA_CACHE = new ConcurrentHashMap<>(CRITERIA_CACHE);
    }
}
