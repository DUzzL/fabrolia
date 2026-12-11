package com.axalotl.fabrolia.common.mixin.orderid;

import com.axalotl.fabrolia.common.regions.CommandState;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.CommandBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;

/**
 * FIX11 c2 (review B1): one command-block tick (the impulse or repeat head and the chain blocks it
 * runs synchronously) is one run against other command-state writers, as in vanilla: on an island
 * worker its inline command-state commands keep the write side from the first to the end of the
 * tick ({@link CommandState#islandRun}).
 */
@Mixin(CommandBlock.class)
public abstract class CommandBlockRunMixin {

    @WrapMethod(method = "tick")
    private void fabrolia$commandBlockRun(BlockState state, ServerLevel level, BlockPos pos, RandomSource random,
                                         Operation<Void> original) {
        CommandState.islandRun(() -> {
            original.call(state, level, pos, random);
        }, level, pos, state);
    }
}
