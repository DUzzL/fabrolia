package com.axalotl.fabrolia.common.mixin.entity;

import com.axalotl.fabrolia.common.regions.MobTurn;
import com.axalotl.fabrolia.common.regions.NetherPortalTransfers;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.world.entity.ConversionParams;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/**
 * A conversion spawns the new mob and then discards the old one. Lightning (villager to witch, pig
 * to zombified piglin) or a dispenser with shears (mooshroom to cow) can hit a mob whose Nether
 * transfer is queued; vanilla's own answer for a mob that left the level is null.
 */
@Mixin(Mob.class)
public abstract class MobConversionPortalReservationMixin {
    @Unique
    protected boolean fabrolia$liveConversionSource() { return ((Mob) (Object) this).isAlive(); }
    @WrapMethod(method = "convertTo(Lnet/minecraft/world/entity/EntityType;Lnet/minecraft/world/entity/ConversionParams;Lnet/minecraft/world/entity/EntitySpawnReason;Lnet/minecraft/world/entity/ConversionParams$AfterConversion;)Lnet/minecraft/world/entity/Mob;")
    private @Nullable Mob fabrolia$departedMobDoesNotConvert(
            EntityType<?> type, ConversionParams params, EntitySpawnReason reason,
            ConversionParams.AfterConversion<?> after, Operation<Mob> original) {
        // Infection intentionally starts with a dead source; a pending cure must not survive a lethal hit.
        boolean alive = MobTurn.active() && fabrolia$liveConversionSource();
        if (MobTurn.gate("convert") && alive && !fabrolia$liveConversionSource()) return null;
        if (NetherPortalTransfers.isSourceMutationBlocked(this)) return null;
        return original.call(type, params, reason, after);
    }
}
