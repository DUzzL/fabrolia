package com.axalotl.fabrolia.common.mixin.mobs;

import com.axalotl.fabrolia.common.regions.MobTurn;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.ai.goal.DoorInteractGoal;
import net.minecraft.world.entity.ai.goal.EatBlockGoal;
import net.minecraft.world.entity.ai.goal.FollowFlockLeaderGoal;
import net.minecraft.world.entity.ai.goal.LlamaFollowCaravanGoal;
import net.minecraft.world.entity.ai.goal.MoveToBlockGoal;
import net.minecraft.world.entity.ai.goal.RemoveBlockGoal;
import net.minecraft.world.entity.animal.equine.Llama;
import net.minecraft.world.entity.animal.fish.AbstractSchoolingFish;
import net.minecraft.world.entity.animal.fox.Fox;
import net.minecraft.world.entity.animal.golem.SnowGolem;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(EatBlockGoal.class)
abstract class MobGoalMixin {
    @Inject(method = "tick", at = @At(value = "INVOKE", ordinal = 0,
            target = "Lnet/minecraft/world/level/Level;getBlockState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;"))
    private void fabrolia$eat(CallbackInfo ci) { MobTurn.gate("graze"); }
}

@Mixin(DoorInteractGoal.class)
abstract class MobDoorMixin {
    @WrapMethod(method = "setOpen")
    private void fabrolia$door(boolean open, Operation<Void> original) {
        if (!MobTurn.active() || !MobTurn.record(() -> original.call(open))) original.call(open);
    }
}

@Mixin(RemoveBlockGoal.class)
abstract class MobRemoveBlockMixin {
    @Shadow private int ticksSinceReachedGoal;

    @Inject(method = "tick", at = @At("HEAD"))
    private void fabrolia$checkTarget(CallbackInfo ci) {
        if (ticksSinceReachedGoal > 60) MobTurn.gate("trample");
    }
}

@Mixin(SnowGolem.class)
abstract class MobSnowMixin {
    @WrapOperation(method = "aiStep", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;setBlockAndUpdate(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;)Z"))
    private boolean fabrolia$snow(Level level, BlockPos pos, BlockState snow, Operation<Boolean> original) {
        if (!MobTurn.active()) return original.call(level, pos, snow);
        BlockPos target = pos.immutable();
        MobTurn.record(() -> {
            if (level.getBlockState(target).isAir() && snow.canSurvive(level, target)) original.call(level, target, snow);
        });
        return true;
    }
}

@Mixin(Fox.FoxEatBerriesGoal.class)
abstract class MobBerryMixin extends MoveToBlockGoal {
    private MobBerryMixin() { super(null, 0, 0); }

    @WrapMethod(method = "onReachedTarget")
    private void fabrolia$pick(Operation<Void> original) {
        if (!MobTurn.active()) original.call();
        else MobTurn.record(() -> {
            if (mob.isAlive() && isValidTarget(mob.level(), blockPos)) original.call();
        });
    }
}

@Mixin(targets = "net.minecraft.world.entity.animal.rabbit.Rabbit$RaidGardenGoal")
abstract class MobGardenMixin {
    @Inject(method = "tick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;getBlockState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;"))
    private void fabrolia$carrots(CallbackInfo ci) { MobTurn.gate("carrots"); }
}

@Mixin(targets = "net.minecraft.world.entity.animal.turtle.Turtle$TurtleLayEggGoal")
abstract class MobNestMixin extends MoveToBlockGoal {
    private MobNestMixin() { super(null, 0, 0); }

    @Inject(method = "tick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/animal/turtle/Turtle;isSilent()Z"), cancellable = true)
    private void fabrolia$nest(CallbackInfo ci) {
        if (MobTurn.gate("nest") && !isValidTarget(mob.level(), blockPos)) ci.cancel();
    }
}

@Mixin(targets = {"net.minecraft.world.entity.monster.Enderman$EndermanTakeBlockGoal",
        "net.minecraft.world.entity.monster.Enderman$EndermanLeaveBlockGoal"})
abstract class MobCarryMixin {
    @WrapMethod(method = "tick")
    private void fabrolia$carry(Operation<Void> original) {
        if (!MobTurn.active() || !MobTurn.record(original::call)) original.call();
    }
}

@Mixin(targets = "net.minecraft.world.entity.monster.Silverfish$SilverfishMergeWithStoneGoal")
abstract class MobInfestMixin {
    @Inject(method = "start", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/LevelAccessor;getBlockState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;"))
    private void fabrolia$infest(CallbackInfo ci) { MobTurn.gate("infest"); }
}

@Mixin(targets = "net.minecraft.world.entity.monster.Silverfish$SilverfishWakeUpFriendsGoal")
abstract class MobWakeMixin {
    @Inject(method = "tick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;getBlockState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;"))
    private void fabrolia$wake(CallbackInfo ci) { MobTurn.gate("wake"); }
}

@Mixin(FollowFlockLeaderGoal.class)
abstract class MobFlockMixin {
    @Inject(method = "canUse", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/animal/fish/AbstractSchoolingFish;level()Lnet/minecraft/world/level/Level;"))
    private void fabrolia$chooseLeader(CallbackInfoReturnable<Boolean> cir) { MobTurn.gate("school"); }
}

@Mixin(AbstractSchoolingFish.class)
abstract class MobLeaveFlockMixin {
    @Inject(method = "stopFollowing", at = @At("HEAD"))
    private void fabrolia$leave(CallbackInfo ci) { MobTurn.gate("school"); }
}

@Mixin(LlamaFollowCaravanGoal.class)
abstract class MobCaravanMixin {
    @Inject(method = "canUse", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/animal/equine/Llama;joinCaravan(Lnet/minecraft/world/entity/animal/equine/Llama;)V"), cancellable = true)
    private void fabrolia$join(CallbackInfoReturnable<Boolean> cir) {
        if (MobTurn.gate("caravan")) cir.setReturnValue(((LlamaFollowCaravanGoal) (Object) this).canUse());
    }
}

@Mixin(Llama.class)
abstract class MobLeaveCaravanMixin {
    @Inject(method = "leaveCaravan", at = @At("HEAD"))
    private void fabrolia$leave(CallbackInfo ci) { MobTurn.gate("caravan"); }
}
