package com.axalotl.fabrolia.common.mixin.orderid;

import com.axalotl.fabrolia.common.regions.DetectorEpochHolder;
import com.axalotl.fabrolia.common.regions.DetectorOrderClock;
import com.axalotl.fabrolia.common.regions.OrderIds;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.attribute.EnvironmentAttribute;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.attribute.EnvironmentAttributeSystem;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.DaylightDetectorBlock;
import net.minecraft.world.level.block.entity.DaylightDetectorBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(DaylightDetectorBlock.class)
abstract class DaylightOrderMixin {
    @WrapMethod(method = "tickEntity")
    private static void fabrolia$sampleOrderEpoch(Level level, BlockPos pos, BlockState state,
            DaylightDetectorBlockEntity detector, Operation<Void> original) {
        long epoch = level instanceof ServerLevel serverLevel ? OrderIds.detectorEpoch(serverLevel)
                : OrderIds.USE_LEGACY_DETECTOR;
        if (epoch == OrderIds.SKIP_DETECTOR) return;
        if (epoch < 0) {
            original.call(level, pos, state, detector);
            return;
        }

        DetectorEpochHolder holder = (DetectorEpochHolder) detector;
        long memo = DetectorOrderClock.memo(epoch);
        if (holder.fabrolia$lastDetectorEpoch() == memo) return;
        var sample = OrderIds.detectorSample((ServerLevel) level, epoch);
        if (sample == null) {
            // The level may not yet have published this boundary or the island may be
            // beyond retained history. Neither case can use another tick's inputs safely.
            if (OrderIds.needsExactDetectorSample()) return;
            original.call(level, pos, state, detector);
            return;
        }
        var previous = OrderIds.enterDetector(new OrderIds.DetectorScope(level.environmentAttributes(), pos, sample));
        try {
            original.call(level, pos, state, detector);
        } finally {
            holder.fabrolia$setDetectorEpoch(memo);
            OrderIds.enterDetector(previous);
        }
    }

    @ModifyExpressionValue(method = "tickEntity", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;getGameTime()J"), require = 1, allow = 1)
    private static long fabrolia$applyOrderEpochGate(long baselineGate, Level level, BlockPos pos) {
        // Keep the native tickEntity update call so observers of that call
        // still see every scheduled detector sample.
        return OrderIds.currentDetector(level.environmentAttributes(), pos) == null ? baselineGate : 0L;
    }

    @WrapOperation(method = "updateSignalStrength", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;getEffectiveSkyBrightness(Lnet/minecraft/core/BlockPos;)I"))
    private static int fabrolia$snapshotSky(Level level, BlockPos pos, Operation<Integer> original) {
        var sample = OrderIds.currentDetector(level.environmentAttributes(), pos);
        return sample == null ? original.call(level, pos)
                : Math.max(level.getBrightness(LightLayer.SKY, pos) - sample.skyDarken(), 0);
    }

    @WrapOperation(method = "updateSignalStrength", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/attribute/EnvironmentAttributeSystem;getValue(Lnet/minecraft/world/attribute/EnvironmentAttribute;Lnet/minecraft/core/BlockPos;)Ljava/lang/Object;"))
    private static Object fabrolia$snapshotSun(EnvironmentAttributeSystem environment,
            EnvironmentAttribute<?> attribute, BlockPos pos, Operation<Object> original) {
        // Only the sun angle is sampled; any other attribute a mod reads here stays live.
        if (attribute != EnvironmentAttributes.SUN_ANGLE) return original.call(environment, attribute, pos);
        var sample = OrderIds.currentDetector(environment, pos);
        return sample == null ? original.call(environment, attribute, pos) : sample.sunAngle();
    }
}
