package com.axalotl.fabrolia.common.mixin.vmp;

import com.ishland.vmp.common.playerwatching.TACSExtension;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Uses VMP's detached general-area snapshot in {@link ChunkMap#collectSpawningChunks} instead of
 * scanning every player, while still invoking {@code playerIsCloseEnoughForSpawning} per local
 * candidate so hooks such as Vanish's mob-spawning exclusion still run.
 */
@Pseudo
@Mixin(value = ChunkMap.class, priority = 1600)
public abstract class FabroliaVmpSpawnCandidateMixin {

    @Shadow
    protected abstract boolean playerIsCloseEnoughForSpawning(
            ServerPlayer player, ChunkPos pos);

    @WrapOperation(
            method = "collectSpawningChunks",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ChunkMap;"
                            + "anyPlayerCloseEnoughForSpawningInternal("
                            + "Lnet/minecraft/world/level/ChunkPos;)Z"),
            require = 1,
            allow = 1)
    private boolean fabrolia$useVmpSpawnCandidates(
            ChunkMap instance, ChunkPos pos, Operation<Boolean> original) {
        Object[] candidates = ((TACSExtension) instance)
                .getAreaPlayerChunkWatchingManager()
                .getPlayersInGeneralAreaMap(pos.pack());
        for (Object candidate : candidates) {
            if (candidate instanceof ServerPlayer player
                    && playerIsCloseEnoughForSpawning(player, pos)) {
                return true;
            }
        }
        return false;
    }
}
