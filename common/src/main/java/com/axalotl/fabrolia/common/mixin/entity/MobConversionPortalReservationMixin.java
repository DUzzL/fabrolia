package com.axalotl.fabrolia.common.mixin.entity;

import com.axalotl.fabrolia.common.regions.NetherPortalTransfers;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.world.entity.ConversionParams;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;

/**
 * A conversion spawns the new mob and then discards the old one. Lightning (villager to witch, pig
 * to zombified piglin) or a dispenser with shears (mooshroom to cow) can hit a mob whose Nether
 * transfer is queued; vanilla's own answer for a mob that left the level is null.
 */
@Mixin(Mob.class)
public abstract class MobConversionPortalReservationMixin {
    @WrapMethod(method = "convertTo(Lnet/minecraft/world/entity/EntityType;Lnet/minecraft/world/entity/ConversionParams;Lnet/minecraft/world/entity/EntitySpawnReason;Lnet/minecraft/world/entity/ConversionParams$AfterConversion;)Lnet/minecraft/world/entity/Mob;")
    private @Nullable Mob fabrolia$departedMobDoesNotConvert(
            EntityType<?> type, ConversionParams params, EntitySpawnReason reason,
            ConversionParams.AfterConversion<?> after, Operation<Mob> original) {
        if (NetherPortalTransfers.isSourceMutationBlocked(this)) return null;
        return original.call(type, params, reason, after);
    }
}
