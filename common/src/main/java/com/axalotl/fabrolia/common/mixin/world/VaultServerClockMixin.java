package com.axalotl.fabrolia.common.mixin.world;

import com.axalotl.fabrolia.common.regions.IslandRegistry;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.RegionizedServer;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.entity.vault.VaultBlockEntity;
import net.minecraft.world.level.block.entity.vault.VaultConfig;
import net.minecraft.world.level.block.entity.vault.VaultServerData;
import net.minecraft.world.level.block.entity.vault.VaultSharedData;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.List;

/**
 * Keeps a vault's deadlines on the clock that reads them. The key click runs on Main and stamps the wall clock, but
 * the vault's block entity compares the stamp with its island's own time: on a lagging island the vault would stay
 * in UNLOCKING until the island catches up. The stamp therefore uses the clock of the island that owns the chunk
 * (looked up by chunk, not by caller). A deadline further ahead than vanilla ever stamps comes from another clock
 * (an old save, a merge into an island with an older clock) and counts as due.
 */
@Mixin(VaultBlockEntity.Server.class)
public abstract class VaultServerClockMixin {

    /** The longest pause vanilla stamps: 14 ticks after the unlock, 20 between two ejected items. */
    private static final long MAX_LEGAL_PAUSE = 20L;

    @WrapOperation(method = "unlock", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerLevel;getGameTime()J"))
    private static long fabrolia$unlockStampOnOwnerClock(ServerLevel level, Operation<Long> original,
                                                         ServerLevel lvl, BlockState state, BlockPos pos,
                                                         VaultConfig config, VaultServerData serverData,
                                                         VaultSharedData sharedData, List<ItemStack> items) {
        long now = original.call(level);
        RegionizedServer rs = RegionScheduler.forLevel(level);
        if (rs == null || !rs.asyncActive) {
            return now;
        }
        IslandRegistry.PIsland owner = rs.islandOwnerOfChunk(ChunkPos.pack(pos));
        if (owner == null || owner.retired) {
            return now;
        }
        return owner.logicalTick;
    }

    @WrapOperation(method = "tick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/block/entity/vault/VaultServerData;stateUpdatingResumesAt()J"))
    private static long fabrolia$clampCrossClockDeadline(VaultServerData data, Operation<Long> original,
                                                         ServerLevel level, BlockPos pos, BlockState state,
                                                         VaultConfig config, VaultServerData serverData,
                                                         VaultSharedData sharedData) {
        long deadline = original.call(data);
        if (deadline - level.getGameTime() > MAX_LEGAL_PAUSE) {
            return level.getGameTime();
        }
        return deadline;
    }
}
