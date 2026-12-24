package com.axalotl.fabrolia.common.mixin.crowd.passive;

import com.axalotl.fabrolia.common.regions.crowd.CrowdPhase;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import java.util.function.BiConsumer;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.animal.allay.Allay;
import net.minecraft.world.entity.animal.allay.AllayAi;
import net.minecraft.world.entity.animal.armadillo.Armadillo;
import net.minecraft.world.entity.animal.panda.Panda;
import net.minecraft.world.entity.animal.sniffer.Sniffer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.storage.loot.LootTable;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(targets = "net.minecraft.world.entity.animal.feline.Cat$CatRelaxOnOwnerGoal")
abstract class CrowdCatGiftMixin {
    @WrapMethod(method = "giveMorningGift")
    private void fabrolia$gift(Operation<Void> original) {
        if (CrowdPhase.active() && !CrowdPhase.inExclusive()) CrowdPhase.runOnCoordinator(original::call);
        else original.call();
    }
}

@Mixin(Sniffer.class)
abstract class CrowdSnifferSeedMixin {
    @Shadow @Final private static EntityDataAccessor<Integer> DATA_DROP_SEED_AT_TICK;

    @WrapMethod(method = "dropSeed")
    private void fabrolia$seedLoot(Operation<Void> original) {
        Sniffer sniffer = (Sniffer) (Object) this;
        if (CrowdPhase.active() && !CrowdPhase.inExclusive()
                && sniffer.getEntityData().get(DATA_DROP_SEED_AT_TICK) == sniffer.tickCount) {
            CrowdPhase.runOnCoordinator(original::call);
        } else {
            original.call();
        }
    }
}

@Mixin(Panda.class)
abstract class CrowdPandaSneezeMixin {
    // The sneeze jumps nearby adult pandas and may drop loot. Protect the whole scan.
    @WrapMethod(method = "afterSneeze")
    private void fabrolia$sneeze(Operation<Void> original) {
        if (CrowdPhase.active() && !CrowdPhase.inExclusive()) CrowdPhase.runOnCoordinator(original::call);
        else original.call();
    }
}

@Mixin(AllayAi.class)
abstract class CrowdAllayDeliverMixin {
    @WrapMethod(method = "throwItem")
    private static void fabrolia$deliver(ServerLevel level, Allay allay, Vec3 destination, Operation<Void> original) {
        if (CrowdPhase.active() && !CrowdPhase.inExclusive()) {
            CrowdPhase.runOnCoordinator(() -> original.call(level, allay, destination));
        } else {
            original.call(level, allay, destination);
        }
    }
}

@Mixin(targets = "net.minecraft.world.entity.animal.dolphin.Dolphin$ItemGoal")
abstract class CrowdDolphinDropMixin {
    @WrapMethod(method = "dropItem")
    private boolean fabrolia$dropHeldItem(Operation<Boolean> original) {
        return CrowdPhase.active() && !CrowdPhase.inExclusive()
                ? CrowdPhase.callOnCoordinator(original::call) : original.call();
    }
}

@Mixin(Armadillo.class)
abstract class CrowdArmadilloScuteMixin {
    @WrapOperation(method = "customServerAiStep", at = @At(value = "INVOKE", target =
            "Lnet/minecraft/world/entity/animal/armadillo/Armadillo;dropFromGiftLootTable(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/resources/ResourceKey;Ljava/util/function/BiConsumer;)Z"))
    private boolean fabrolia$shed(Armadillo armadillo, ServerLevel level, ResourceKey<LootTable> table,
                                  BiConsumer<ServerLevel, ItemStack> drop, Operation<Boolean> original) {
        return CrowdPhase.active() && !CrowdPhase.inExclusive()
                ? CrowdPhase.callOnCoordinator(() -> original.call(armadillo, level, table, drop))
                : original.call(armadillo, level, table, drop);
    }
}

@Mixin(targets = "net.minecraft.world.entity.animal.panda.Panda$PandaSitGoal")
abstract class CrowdPandaFoodDropMixin {
    @Shadow @Final private Panda this$0;

    @WrapMethod(method = "stop")
    private void fabrolia$dropFood(Operation<Void> original) {
        if (CrowdPhase.active() && !CrowdPhase.inExclusive() && !this$0.getItemBySlot(EquipmentSlot.MAINHAND).isEmpty()) {
            CrowdPhase.runOnCoordinator(original::call);
        } else {
            original.call();
        }
    }
}
