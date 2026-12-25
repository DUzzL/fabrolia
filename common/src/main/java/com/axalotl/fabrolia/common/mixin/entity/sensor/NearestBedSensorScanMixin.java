package com.axalotl.fabrolia.common.mixin.entity.sensor;

import com.axalotl.fabrolia.common.utils.BrainCompatibility;
import com.axalotl.fabrolia.common.utils.PoiSearch;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.datafixers.util.Pair;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.entity.ai.sensing.NearestBedSensor;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.function.Predicate;
import java.util.stream.Stream;

/** The bed candidates are collected at once, so the search can run as a loop. */
@Mixin(NearestBedSensor.class)
public class NearestBedSensorScanMixin {
    @WrapOperation(method = "doTick(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/Mob;)V",
            require = 0, allow = 1, at = @At(value = "INVOKE", target =
            "Lnet/minecraft/world/entity/ai/village/poi/PoiManager;findAllWithType(Ljava/util/function/Predicate;Ljava/util/function/Predicate;Lnet/minecraft/core/BlockPos;ILnet/minecraft/world/entity/ai/village/poi/PoiManager$Occupancy;)Ljava/util/stream/Stream;"))
    private Stream<Pair<Holder<PoiType>, BlockPos>> fabrolia$searchByLoop(PoiManager manager,
            Predicate<Holder<PoiType>> type, Predicate<BlockPos> filter, BlockPos center, int radius,
            PoiManager.Occupancy occupancy, Operation<Stream<Pair<Holder<PoiType>, BlockPos>>> original) {
        if (BrainCompatibility.nativePoiCallers() && PoiSearch.supports(manager)) {
            return PoiSearch.findAllWithType(manager, type, filter, center, radius, occupancy);
        }
        return original.call(manager, type, filter, center, radius, occupancy);
    }
}
