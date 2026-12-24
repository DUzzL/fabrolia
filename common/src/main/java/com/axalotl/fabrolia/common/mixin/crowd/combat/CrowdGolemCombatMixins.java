package com.axalotl.fabrolia.common.mixin.crowd.combat;

import com.axalotl.fabrolia.common.regions.crowd.CrowdCombat;
import com.axalotl.fabrolia.common.regions.crowd.CrowdPhase;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ai.goal.OfferFlowerGoal;
import net.minecraft.world.entity.ai.goal.target.DefendVillageTargetGoal;
import net.minecraft.world.entity.animal.golem.SnowGolem;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.gameevent.GameEvent;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(DefendVillageTargetGoal.class)
abstract class CrowdGolemDefenseMixin {
    @WrapOperation(method = "canUse()Z", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/npc/villager/Villager;getPlayerReputation(Lnet/minecraft/world/entity/player/Player;)I"))
    private int fabrolia$readGossip(Villager villager, Player player, Operation<Integer> original) {
        // Snapshot reputation outside any foreign Villager gossip mutation. Empty searches never stop.
        return CrowdCombat.needsStop() ? CrowdPhase.callOnCoordinator(() -> original.call(villager, player))
                : original.call(villager, player);
    }
}

@Mixin(OfferFlowerGoal.class)
abstract class CrowdGolemFlowerMixin {
    @WrapMethod(method = "stop()V")
    private void fabrolia$finishGift(Operation<Void> original) {
        // A recipient copper golem can be outside the giving golem's contact neighbourhood.
        if (CrowdCombat.needsStop()) CrowdPhase.runOnCoordinator(original::call);
        else original.call();
    }
}

@Mixin(SnowGolem.class)
abstract class CrowdSnowGolemTrailMixin {
    @WrapOperation(method = "aiStep()V", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/block/state/BlockState;canSurvive(Lnet/minecraft/world/level/LevelReader;Lnet/minecraft/core/BlockPos;)Z"))
    private boolean fabrolia$placeSnow(BlockState snow, LevelReader reader, BlockPos pos, Operation<Boolean> original) {
        boolean canSurvive = original.call(snow, reader, pos);
        if (!canSurvive || !CrowdCombat.needsStop()) return canSurvive;
        Level level = (Level) reader;
        CrowdPhase.runOnCoordinator(() -> {
            if (level.getBlockState(pos).isAir() && original.call(snow, level, pos)) {
                level.setBlockAndUpdate(pos, snow);
                level.gameEvent(GameEvent.BLOCK_PLACE, pos, GameEvent.Context.of((Entity) (Object) this, snow));
            }
        });
        // The placement branch and its event have already executed together under the stop.
        return false;
    }
}
