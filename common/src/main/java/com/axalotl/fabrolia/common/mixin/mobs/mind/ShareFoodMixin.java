package com.axalotl.fabrolia.common.mixin.mobs.mind;

import com.axalotl.fabrolia.common.regions.MobTurn;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.behavior.TradeWithVillager;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.npc.villager.VillagerProfession;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import java.util.function.Predicate;

@Mixin(TradeWithVillager.class)
abstract class ShareFoodMixin {
    @Unique private static final String SPLIT = "Lnet/minecraft/world/entity/ai/behavior/TradeWithVillager;throwHalfStack(Lnet/minecraft/world/entity/npc/villager/Villager;Ljava/util/function/Predicate;Lnet/minecraft/world/entity/LivingEntity;)V";

    @Unique
    private static boolean fabrolia$trading(Villager giver, LivingEntity recipient) {
        return giver.isAlive() && recipient.isAlive() && giver.distanceToSqr(recipient) <= 5.0
                && giver.getBrain().isMemoryValue(MemoryModuleType.INTERACTION_TARGET, recipient);
    }

    @WrapOperation(method = "tick", at = @At(value = "INVOKE", target = SPLIT, ordinal = 0))
    private void fabrolia$food(Villager giver, Predicate<ItemStack> items, LivingEntity recipient, Operation<Void> original) {
        if (!MobTurn.active()) original.call(giver, items, recipient);
        else MobTurn.record(() -> {
            if (fabrolia$trading(giver, recipient) && giver.hasExcessFood()
                    && (giver.getVillagerData().profession().is(VillagerProfession.FARMER)
                    || ((Villager) recipient).wantsMoreFood())) original.call(giver, items, recipient);
        });
    }

    @WrapOperation(method = "tick", at = @At(value = "INVOKE", target = SPLIT, ordinal = 1))
    private void fabrolia$wheat(Villager giver, Predicate<ItemStack> items, LivingEntity recipient, Operation<Void> original) {
        if (!MobTurn.active()) original.call(giver, items, recipient);
        else MobTurn.record(() -> {
            if (fabrolia$trading(giver, recipient) && giver.getVillagerData().profession().is(VillagerProfession.FARMER)
                    && giver.getInventory().countItem(Items.WHEAT) > Items.WHEAT.getDefaultMaxStackSize() / 2) {
                original.call(giver, items, recipient);
            }
        });
    }

    @WrapOperation(method = "tick", at = @At(value = "INVOKE", target = SPLIT, ordinal = 2))
    private void fabrolia$requested(Villager giver, Predicate<ItemStack> items, LivingEntity recipient, Operation<Void> original) {
        if (!MobTurn.active()) original.call(giver, items, recipient);
        else MobTurn.record(() -> {
            if (fabrolia$trading(giver, recipient)) original.call(giver, items, recipient);
        });
    }
}
