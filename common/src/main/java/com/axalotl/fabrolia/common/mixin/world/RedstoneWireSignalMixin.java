package com.axalotl.fabrolia.common.mixin.world;

import com.axalotl.fabrolia.common.utils.WireSignal;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.world.level.block.RedstoneWireBlock;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Moves {@code RedstoneWireBlock#shouldSignal} to per-thread state ({@link WireSignal}) so concurrent
 * island wire evaluations do not suppress or prematurely re-enable signal reads on other islands.
 * Under Lithium's {@code block.redstone_wire}, {@code getBlockSignal} cancels at head so reads stay true.
 */
@Mixin(RedstoneWireBlock.class)
public abstract class RedstoneWireSignalMixin {

    @WrapOperation(method = {"getSignal", "getDirectSignal", "isSignalSource"},
            at = @At(value = "FIELD",
                    target = "Lnet/minecraft/world/level/block/RedstoneWireBlock;shouldSignal:Z",
                    opcode = Opcodes.GETFIELD),
            require = 3)
    private boolean fabrolia$readThreadSignal(RedstoneWireBlock self, Operation<Boolean> original) {
        return WireSignal.get();
    }

    @WrapOperation(method = "getBlockSignal",
            at = @At(value = "FIELD",
                    target = "Lnet/minecraft/world/level/block/RedstoneWireBlock;shouldSignal:Z",
                    opcode = Opcodes.PUTFIELD),
            require = 2)
    private void fabrolia$writeThreadSignal(RedstoneWireBlock self, boolean value, Operation<Void> original) {
        WireSignal.set(value);
    }
}
