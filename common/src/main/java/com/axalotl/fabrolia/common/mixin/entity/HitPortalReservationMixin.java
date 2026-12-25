package com.axalotl.fabrolia.common.mixin.entity;

import com.axalotl.fabrolia.common.regions.NetherPortalTransfers;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
import net.minecraft.world.entity.projectile.ShulkerBullet;
import org.spongepowered.asm.mixin.Mixin;

/**
 * An entity that waits for its Nether side has left the level. The removal that a hit asks for was refused, but its
 * effect came all the same: an End crystal exploded beside the portal and arrived in the Nether unharmed.
 */
@Mixin({EndCrystal.class, ExperienceOrb.class, ShulkerBullet.class})
public abstract class HitPortalReservationMixin {
    @WrapMethod(method = "hurtServer")
    private boolean fabrolia$guardReservedDamage(ServerLevel level, DamageSource source,
                                                float damage, Operation<Boolean> original) {
        if (NetherPortalTransfers.isSourceMutationBlocked(this)) return false;
        return original.call(level, source, damage);
    }
}
