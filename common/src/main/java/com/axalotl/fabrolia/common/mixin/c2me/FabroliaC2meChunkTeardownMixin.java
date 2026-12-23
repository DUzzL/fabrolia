package com.axalotl.fabrolia.common.mixin.c2me;

import com.axalotl.fabrolia.common.regions.AfterIslandTick;
import com.axalotl.fabrolia.common.regions.LevelAccess;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.server.level.ThreadedLevelLightEngine;
import net.minecraft.world.level.ChunkPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.concurrent.CompletableFuture;

/**
 * Before C2ME saves an unloaded chunk and takes it apart it waits for the light engine. Here it also waits for the
 * tick that the chunk's island is in ({@link AfterIslandTick}). C2ME looks afterwards whether somebody wants the
 * chunk again.
 */
@Mixin(targets = "com.ishland.c2me.rewrites.chunksystem.common.statuses.ReadFromDisk", remap = false)
public abstract class FabroliaC2meChunkTeardownMixin {

    @WrapOperation(
            method = "syncWithLightEngine",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ThreadedLevelLightEngine;"
                            + "waitForPendingTasks(II)Ljava/util/concurrent/CompletableFuture;"),
            require = 1)
    private CompletableFuture<?> fabrolia$afterTheIslandTick(ThreadedLevelLightEngine lightEngine, int chunkX,
                                                             int chunkZ, Operation<CompletableFuture<?>> original) {
        CompletableFuture<?> light = original.call(lightEngine, chunkX, chunkZ);
        CompletableFuture<Void> tick =
                AfterIslandTick.at(((LevelAccess) lightEngine.chunkMap).fabrolia$level(), ChunkPos.pack(chunkX, chunkZ));
        return tick == null ? light : light.thenCombine(tick, (lit, over) -> lit);
    }
}
