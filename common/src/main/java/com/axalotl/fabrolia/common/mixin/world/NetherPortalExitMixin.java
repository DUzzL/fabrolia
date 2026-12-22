package com.axalotl.fabrolia.common.mixin.world;

import com.axalotl.fabrolia.common.regions.NetherPortalPreparation;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.BlockUtil;
import net.minecraft.world.level.block.NetherPortalBlock;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.portal.PortalForcer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.Optional;

/**
 * A worker that prepares a transfer runs vanilla's {@code getExitPortal}, but neither loads
 * chunks nor builds: the search and the creation in it answer from the prepared request.
 */
@Mixin(NetherPortalBlock.class)
public abstract class NetherPortalExitMixin {

    @WrapOperation(method = "getExitPortal", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/portal/PortalForcer;findClosestPortalPosition(Lnet/minecraft/core/BlockPos;ZLnet/minecraft/world/level/border/WorldBorder;)Ljava/util/Optional;"))
    private Optional<BlockPos> fabrolia$searchPreparedColumns(
            PortalForcer forcer, BlockPos approximateExitPos, boolean toNether, WorldBorder worldBorder,
            Operation<Optional<BlockPos>> original) {
        NetherPortalPreparation.Request request = NetherPortalPreparation.resolving();
        return request != null ? request.closestExit()
                : original.call(forcer, approximateExitPos, toNether, worldBorder);
    }

    @WrapOperation(method = "getExitPortal", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/portal/PortalForcer;createPortal(Lnet/minecraft/core/BlockPos;Lnet/minecraft/core/Direction$Axis;)Ljava/util/Optional;"))
    private Optional<BlockUtil.FoundRectangle> fabrolia$leaveCreationToMain(
            PortalForcer forcer, BlockPos origin, Direction.Axis portalAxis,
            Operation<Optional<BlockUtil.FoundRectangle>> original) {
        NetherPortalPreparation.Request request = NetherPortalPreparation.resolving();
        return request != null ? request.createdExit() : original.call(forcer, origin, portalAxis);
    }
}
