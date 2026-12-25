package com.axalotl.fabrolia.common.mixin.servux;

import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.RegionalPlayerEntityTicksV2;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;

/**
 * Routes off-Main Servux structure watch updates to Main: Servux writes a plain per-player
 * map iterated on Main, while Fabrolia may mark chunks pending from island workers.
 */
@Pseudo
@Mixin(targets = "fi.dy.masa.servux.dataproviders.StructureDataProvider", remap = false)
public abstract class ServuxStructureWatchMainRouteMixin {

    @WrapMethod(
            method = "onStartedWatchingChunk(Lnet/minecraft/server/level/ServerPlayer;"
                    + "Lnet/minecraft/world/level/chunk/LevelChunk;)V",
            remap = false)
    private void fabrolia$routeStructureWatchToMain(ServerPlayer player, LevelChunk chunk,
                                                    Operation<Void> original) {
        if (!RegionScheduler.isActive()
                || RegionalPlayerEntityTicksV2.isPhysicalServerThread(player.level().getServer())) {
            original.call(player, chunk);
            return;
        }
        RegionScheduler.enqueueGlobalMainOnly(() -> original.call(player, chunk));
    }
}
