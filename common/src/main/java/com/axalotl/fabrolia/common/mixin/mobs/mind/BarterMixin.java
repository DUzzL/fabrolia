package com.axalotl.fabrolia.common.mixin.mobs.mind;

import com.axalotl.fabrolia.common.regions.MobTurn;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.monster.piglin.Piglin;
import net.minecraft.world.entity.monster.piglin.PiglinAi;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(PiglinAi.class)
abstract class BarterMixin {
    // This is the one visibility query that calls canSee on the nearby piglins' lazy caches.
    @Inject(method = "angerNearbyPiglins", at = @At("HEAD"))
    private static void fabrolia$witnesses(CallbackInfo ci) {
        MobTurn.gate("piglin witnesses");
    }

    // Mob.aiStep checks the offhand again before picking up the next ingot in this same turn.
    @Inject(method = "stopHoldingOffHandItem", at = @At("HEAD"), cancellable = true)
    private static void fabrolia$barter(ServerLevel level, Piglin piglin, boolean barter, CallbackInfo ci) {
        if (!MobTurn.active()) return;
        ItemStack held = piglin.getOffhandItem();
        MobTurn.gate("barter");
        if (!piglin.isAlive() || piglin.getOffhandItem() != held || held.isEmpty()
                || barter && (held.has(DataComponents.BLOCKS_ATTACKS)
                || piglin.getBrain().hasMemoryValue(MemoryModuleType.ADMIRING_ITEM))) ci.cancel();
    }
}
