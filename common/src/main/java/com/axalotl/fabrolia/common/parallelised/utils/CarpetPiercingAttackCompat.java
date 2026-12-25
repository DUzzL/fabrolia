package com.axalotl.fabrolia.common.parallelised.utils;

import net.minecraft.core.component.DataComponents;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.PiercingWeapon;

/**
 * Bridges Carpet's synthetic entity attack to vanilla's piercing-weapon path without referencing
 * Carpet types (optional dependency). Unlike {@link ServerPlayer#attack}, a rejected piercing
 * attempt must not reset attack cooldown or a continuously scheduled action can never become ready.
 */
public final class CarpetPiercingAttackCompat {

    private static final int VANILLA_PIERCING_GRACE_TICKS = 5;

    private CarpetPiercingAttackCompat() {}

    /** Returns true if the main-hand item is a piercing weapon and Carpet's attack body should be cancelled. */
    public static boolean tryHandleAttack(ServerPlayer player) {
        ItemStack stack = player.getItemInHand(InteractionHand.MAIN_HAND);
        PiercingWeapon piercingWeapon = stack.get(DataComponents.PIERCING_WEAPON);
        if (piercingWeapon == null) {
            return false;
        }

        // Preserve Carpet's activity bookkeeping, but never its unconditional cooldown reset.
        player.resetLastActionTime();
        if (!player.cannotAttackWithItem(stack, VANILLA_PIERCING_GRACE_TICKS)) {
            piercingWeapon.attack(player, EquipmentSlot.MAINHAND);
        }
        return true;
    }
}
