package com.axalotl.fabrolia.common.mixin.crowd.combat;

import com.axalotl.fabrolia.common.regions.crowd.CrowdCombat;
import com.axalotl.fabrolia.common.regions.crowd.CrowdPhase;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Enderman;
import net.minecraft.world.entity.monster.Ravager;
import net.minecraft.world.entity.monster.Shulker;
import net.minecraft.world.entity.monster.cubemob.SulfurCube;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(Creeper.class)
abstract class CrowdCreeperExplosionMixin {
    @WrapMethod(method = "explodeCreeper()V")
    private void fabrolia$explode(Operation<Void> original) {
        // This entry precedes the explosion monitor, the cloud spawn, and removal.
        if (CrowdCombat.needsStop()) CrowdPhase.runOnCoordinator(original::call);
        else original.call();
    }
}

@Mixin(SulfurCube.class)
abstract class CrowdSulfurFuseMixin {
    @WrapMethod(method = "tickFuse()V")
    private void fabrolia$explode(Operation<Void> original) {
        int fuse = ((SulfurCube) (Object) this).getFuse();
        if ((fuse == 0 || fuse == 1) && CrowdCombat.needsStop()) CrowdPhase.runOnCoordinator(original::call);
        else original.call();
    }
}

@Mixin(Enderman.class)
abstract class CrowdEndermanTeleportMixin {
    @WrapMethod(method = "teleport(DDD)Z")
    private boolean fabrolia$teleport(double x, double y, double z, Operation<Boolean> original) {
        // Keep the live destination check, teleport and departure event together.
        return CrowdCombat.needsStop() ? CrowdPhase.callOnCoordinator(() -> original.call(x, y, z)) : original.call(x, y, z);
    }
}

@Mixin(Shulker.class)
abstract class CrowdShulkerCombatMixin {
    @WrapMethod(method = "teleportSomewhere()Z")
    private boolean fabrolia$relocate(Operation<Boolean> original) {
        return CrowdCombat.needsStop() ? CrowdPhase.callOnCoordinator(original::call) : original.call();
    }

    @WrapMethod(method = "onPeekAmountChange()V")
    private void fabrolia$displaceFromShell(Operation<Void> original) {
        if (CrowdCombat.needsStop()) CrowdPhase.runOnCoordinator(original::call);
        else original.call();
    }

    @WrapOperation(method = "tick()V", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/block/Block;stepOn(Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/entity/Entity;)V"))
    private void fabrolia$breakBrittleIce(Block block, Level level, BlockPos pos, BlockState state, Entity shulker,
                                         Operation<Void> original) {
        if (CrowdCombat.needsStop()) {
            CrowdPhase.runOnCoordinator(() -> {
                BlockState live = level.getBlockState(pos);
                if (live.is(Blocks.BRITTLE_ICE)) original.call(block, level, pos, live, shulker);
            });
        } else original.call(block, level, pos, state, shulker);
    }
}

@Mixin(Ravager.class)
abstract class CrowdRavagerRoarMixin {
    @WrapOperation(method = "aiStep()V", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerLevel;destroyBlock(Lnet/minecraft/core/BlockPos;ZLnet/minecraft/world/entity/Entity;)Z"))
    private boolean fabrolia$trampleLeaves(ServerLevel level, BlockPos pos, boolean drop, Entity ravager,
                                           Operation<Boolean> original) {
        if (!CrowdCombat.needsStop()) return original.call(level, pos, drop, ravager);
        return CrowdPhase.callOnCoordinator(() -> level.getBlockState(pos).getBlock() instanceof LeavesBlock
                && original.call(level, pos, drop, ravager));
    }

    @WrapMethod(method = "roar()V")
    private void fabrolia$roar(Operation<Void> original) {
        if (CrowdCombat.needsStop()) CrowdPhase.runOnCoordinator(original::call);
        else original.call();
    }
}
