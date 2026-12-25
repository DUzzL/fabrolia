package com.axalotl.fabrolia.common.mixin.timer;

import com.axalotl.fabrolia.common.regions.TimerClocks;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.world.entity.ai.behavior.StrollToPoiList;
import org.apache.commons.lang3.mutable.MutableLong;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Heals future residue in {@code StrollToPoiList}'s lambda-captured throttle ({@link TimerClocks}). */
@Mixin(StrollToPoiList.class)
public abstract class StrollToPoiListTimerClockMixin {

    @WrapOperation(method = "lambda$create$2",
            at = @At(value = "INVOKE", target = "Lorg/apache/commons/lang3/mutable/MutableLong;longValue()J",
                    remap = false),
            require = 1, allow = 1)
    private static long fabrolia$healFutureStroll(MutableLong nextOkStartTime, Operation<Long> original,
                                                  @Local(argsOnly = true) long timestamp) {
        return TimerClocks.healFutureStart(nextOkStartTime, original.call(nextOkStartTime), timestamp,
                TimerClocks.STROLL_TO_POI_LIST_MAX_LEAD);
    }
}
