package com.axalotl.fabrolia.common.mixin.entity;

import com.axalotl.fabrolia.common.regions.ForeignEntityEffects;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.enchantment.EnchantedItemInUse;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.effects.EnchantmentEntityEffect;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Thorns and the {@code post_attack} effects of datapacks can act on a shooter who is on another island. */
@Mixin(Enchantment.class)
public abstract class EnchantmentMixin {

    @WrapOperation(
            method = "doPostAttack(Lnet/minecraft/world/item/enchantment/TargetedConditionalEffect;"
                    + "Lnet/minecraft/server/level/ServerLevel;I"
                    + "Lnet/minecraft/world/item/enchantment/EnchantedItemInUse;"
                    + "Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/damagesource/DamageSource;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/item/enchantment/effects/EnchantmentEntityEffect;apply("
                            + "Lnet/minecraft/server/level/ServerLevel;I"
                            + "Lnet/minecraft/world/item/enchantment/EnchantedItemInUse;"
                            + "Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/phys/Vec3;)V"))
    private static void fabrolia$applyOnTheTargetsIsland(EnchantmentEntityEffect effect, ServerLevel level,
                                                         int enchantmentLevel, EnchantedItemInUse item,
                                                         Entity target, Vec3 position,
                                                         Operation<Void> original) {
        ForeignEntityEffects.apply(level, target, "enchantment effect on a distant entity", () -> {
            original.call(effect, level, enchantmentLevel, item, target, position);
            return true;
        });
    }
}
