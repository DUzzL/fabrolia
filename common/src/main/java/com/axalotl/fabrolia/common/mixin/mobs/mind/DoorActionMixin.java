package com.axalotl.fabrolia.common.mixin.mobs.mind;

import com.axalotl.fabrolia.common.regions.MobMemories;
import com.axalotl.fabrolia.common.regions.MobTurn;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.behavior.InteractWithDoor;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(InteractWithDoor.class)
abstract class DoorActionMixin {
    @WrapMethod(method = "isMobComingThroughDoor")
    private static boolean fabrolia$approaching(Brain<?> brain, BlockPos pos, Operation<Boolean> original) {
        MobMemories other = (MobMemories) brain;
        if (!other.fabrolia$readsPeer()) return original.call(brain, pos);
        var step = other.fabrolia$doorAtCut();
        return step != null && step.contains(pos);
    }

    @WrapOperation(method = {"lambda$create$2", "closeDoorsThatIHaveOpenedOrPassedThrough"}, require = 3,
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/block/DoorBlock;setOpen(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/level/Level;Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/core/BlockPos;Z)V"))
    private static void fabrolia$changeDoor(DoorBlock door, Entity actor, Level level, BlockState state,
            BlockPos pos, boolean open, Operation<Void> original) {
        if (!MobTurn.active()) {
            original.call(door, actor, level, state, pos, open);
            return;
        }
        MobTurn.record(() -> {
            BlockState live = level.getBlockState(pos);
            if (live.is(door) && door.isOpen(live) != open) original.call(door, actor, level, live, pos, open);
        });
    }
}
