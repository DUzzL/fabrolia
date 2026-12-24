package com.axalotl.fabrolia.common.mixin.crowd.combat;

import com.axalotl.fabrolia.common.regions.crowd.CrowdCombat;
import com.axalotl.fabrolia.common.regions.crowd.CrowdPhase;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ai.behavior.declarative.BehaviorBuilder;
import net.minecraft.world.entity.ai.behavior.declarative.MemoryAccessor;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.monster.piglin.Piglin;
import net.minecraft.world.entity.monster.piglin.PiglinAi;
import net.minecraft.world.entity.monster.piglin.StartHuntingHoglin;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(StartHuntingHoglin.class)
abstract class CrowdPiglinHuntMixin {
    @WrapMethod(method = "lambda$create$2(Lnet/minecraft/world/entity/ai/behavior/declarative/BehaviorBuilder$Instance;Lnet/minecraft/world/entity/ai/behavior/declarative/MemoryAccessor;Lnet/minecraft/world/entity/ai/behavior/declarative/MemoryAccessor;Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/monster/piglin/Piglin;J)Z")
    private static boolean fabrolia$hunt(BehaviorBuilder.Instance<Piglin> instance, MemoryAccessor<?, ?> nearby,
                                         MemoryAccessor<?, ?> prey, ServerLevel level, Piglin piglin, long time,
                                         Operation<Boolean> original) {
        if (piglin.isBaby() || !CrowdCombat.needsStop()) return original.call(instance, nearby, prey, level, piglin, time);
        return CrowdPhase.callOnCoordinator(() -> {
            // The declarative preconditions ran before the stop; an earlier hunt may have just marked this piglin.
            var brain = piglin.getBrain();
            return !brain.hasMemoryValue(MemoryModuleType.HUNTED_RECENTLY)
                    && !brain.hasMemoryValue(MemoryModuleType.ANGRY_AT)
                    && original.call(instance, nearby, prey, level, piglin, time);
        });
    }
}

@Mixin(PiglinAi.class)
abstract class CrowdPiglinNearbyAngerMixin {
    @WrapMethod(method = "stopHoldingOffHandItem(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/monster/piglin/Piglin;Z)V")
    private static void fabrolia$finishAdmiring(ServerLevel level, Piglin piglin, boolean barter, Operation<Void> original) {
        // The virtual equipment path can drop an item under Mob's equipment/region monitor.
        if (CrowdCombat.needsStop()) CrowdPhase.runOnCoordinator(() -> original.call(level, piglin, barter));
        else original.call(level, piglin, barter);
    }

    @WrapMethod(method = "angerNearbyPiglins(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/player/Player;Z)V")
    private static void fabrolia$angerForContainer(ServerLevel level, Player player, boolean heedSight,
                                                   Operation<Void> original) {
        if (CrowdCombat.needsStop()) CrowdPhase.runOnCoordinator(() -> original.call(level, player, heedSight));
        else original.call(level, player, heedSight);
    }
}
