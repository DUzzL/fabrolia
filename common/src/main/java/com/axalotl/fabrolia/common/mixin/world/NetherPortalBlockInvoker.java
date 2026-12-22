package com.axalotl.fabrolia.common.mixin.world;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.NetherPortalBlock;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.portal.TeleportTransition;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(NetherPortalBlock.class)
public interface NetherPortalBlockInvoker {
    @Invoker("getExitPortal")
    @Nullable TeleportTransition fabrolia$getExitPortal(ServerLevel newLevel, Entity entity, BlockPos portalEntryPos,
            BlockPos approximateExitPos, boolean toNether, WorldBorder worldBorder);
}
