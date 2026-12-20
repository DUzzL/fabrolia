package com.axalotl.fabrolia.common.mixin.world;

import com.axalotl.fabrolia.common.regions.PistonTrapdoorWaterAccess;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.piston.PistonMovingBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluids;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(PistonMovingBlockEntity.class)
abstract class PistonTrapdoorWaterMixin {
    @Unique private static final boolean FABROLIA_DEFER_PISTON_WATER =
            Boolean.getBoolean("fabrolia.deferPistonTrapdoorFluid");

    @Inject(method = "tick", at = @At("RETURN"))
    private static void fabrolia$trackNormalRestore(Level level, BlockPos pos, BlockState moving,
            PistonMovingBlockEntity entity, CallbackInfo ci) {
        fabrolia$trackRestore(level, pos, entity);
    }

    @Inject(method = "finalTick", at = @At("RETURN"))
    private void fabrolia$trackEarlyRestore(CallbackInfo ci) {
        if (!FABROLIA_DEFER_PISTON_WATER) return;
        var entity = (PistonMovingBlockEntity) (Object) this;
        fabrolia$trackRestore(entity.getLevel(), entity.getBlockPos(), entity);
    }

    @Unique
    private static void fabrolia$trackRestore(Level level, BlockPos pos, PistonMovingBlockEntity entity) {
        if (!FABROLIA_DEFER_PISTON_WATER || !(level instanceof ServerLevel server) || !entity.isRemoved()
                || !entity.isExtending() || entity.getMovementDirection() != Direction.DOWN) return;
        BlockState state = server.getBlockState(pos);
        if (!(state.getBlock() instanceof TrapDoorBlock)
                || !state.getValue(TrapDoorBlock.OPEN) || !state.getValue(TrapDoorBlock.WATERLOGGED)
                || !entity.getMovedState().is(state.getBlock())
                || !server.getBlockState(pos.below()).is(Blocks.BUBBLE_COLUMN)) return;
        // Restrict this opt-in to the vulnerable layout: a descending open, waterlogged
        // trapdoor in a pearl bubble column, immediately beside its tripwire.
        boolean hasTripwire = false;
        for (Direction side : Direction.Plane.HORIZONTAL) {
            if (server.getBlockState(pos.relative(side)).is(Blocks.TRIPWIRE)) {
                hasTripwire = true;
                break;
            }
        }
        if (!hasTripwire) return;
        ((PistonTrapdoorWaterAccess) server).fabrolia$markRestoredTrapdoor(
                pos, state, server.getGameTime(), Fluids.WATER.getTickDelay(server));
    }
}
