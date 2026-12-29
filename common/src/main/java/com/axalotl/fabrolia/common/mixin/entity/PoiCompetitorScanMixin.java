package com.axalotl.fabrolia.common.mixin.entity;

import com.axalotl.fabrolia.common.utils.JobSiteNeighbors;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.core.GlobalPos;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.behavior.PoiCompetitorScan;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.List;
import java.util.stream.Stream;

@Mixin(PoiCompetitorScan.class)
public class PoiCompetitorScanMixin {
    @WrapOperation(method = "lambda$create$3", at = @At(value = "INVOKE", target = "Ljava/util/List;stream()Ljava/util/stream/Stream;"))
    private static Stream<LivingEntity> fabrolia$onlyPossibleRivals(List<LivingEntity> nearby,
            Operation<Stream<LivingEntity>> original, @Local(argsOnly = true) GlobalPos site) {
        return nearby instanceof JobSiteNeighbors scanned && scanned.noRivalAt(site)
                ? Stream.empty() : original.call(nearby);
    }
}
