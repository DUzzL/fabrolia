package com.axalotl.fabrolia.common.mixin.entity;

import com.axalotl.fabrolia.common.regions.CopperContainerFootprint;
import com.axalotl.fabrolia.common.regions.CopperIslandClaims;
import com.axalotl.fabrolia.common.regions.FabroliaLocks;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.animal.golem.CopperGolem;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.ContainerOpenersCounter;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

@Mixin(CopperGolem.class)
public class CopperGolemMixin implements CopperContainerFootprint.OpenChest {
    @Unique
    private static final Object lock = new Object();

    @Shadow
    private BlockPos openedChestPos;

    @Override
    public BlockPos fabrolia$openCopperContainerPos() { return openedChestPos; }

    @WrapMethod(method = "customServerAiStep")
    private void fabrolia$claimMainContainerTurn(ServerLevel level, Operation<Void> original) {
        CopperGolem golem = (CopperGolem) (Object) this;
        if (CopperIslandClaims.mainNeedsClaims(level)) {
            CopperIslandClaims.onMain(level, golem, () -> original.call(level));
        } else {
            original.call(level);
        }
    }

    /**
     * Snapshot {@code openedChestPos} once under the lane lock: {@code tickLockOr} is per-region,
     * so another region can clear the field concurrently between vanilla's three reads.
     */
    @WrapMethod(method = "hasContainerOpen")
    private boolean hasContainerOpen(ContainerOpenersCounter container, BlockPos blockPos, Operation<Boolean> original) {
        BlockPos open;
        synchronized (FabroliaLocks.tickLockOr(lock)) {
            open = this.openedChestPos;
        }
        if (open == null) {
            return false;
        }
        CopperGolem self = (CopperGolem) (Object) this;
        // A distant chest from a teleported golem cannot match this chest or its connected half;
        // preserve vanilla's bounds check and chunk lookup without racing the remote palette.
        if ((open.getY() != blockPos.getY()
                || Math.abs((long) open.getX() - blockPos.getX()) + Math.abs((long) open.getZ() - blockPos.getZ()) > 1)
                && self.level() instanceof ServerLevel level && CopperIslandClaims.unownedOpenerState(level, open)) {
            if (level.isInValidBounds(open)) level.getChunkAt(open);
            return false;
        }
        BlockState state = self.level().getBlockState(open);
        if (open.equals(blockPos)) {
            return true;
        }
        return state.getBlock() instanceof ChestBlock
                && state.getValue(ChestBlock.TYPE) != ChestType.SINGLE
                && ChestBlock.getConnectedBlockPos(open, state).equals(blockPos);
    }

    @WrapMethod(method = "setOpenedChestPos")
    private void setOpenedChestPos(BlockPos openedChestPos, Operation<Void> original) {
        synchronized (FabroliaLocks.tickLockOr(lock)) {
            original.call(openedChestPos);
        }
    }

    @WrapMethod(method = "clearOpenedChestPos")
    private void clearOpenedChestPos(Operation<Void> original) {
        synchronized (FabroliaLocks.tickLockOr(lock)) {
            original.call();
        }
    }
}