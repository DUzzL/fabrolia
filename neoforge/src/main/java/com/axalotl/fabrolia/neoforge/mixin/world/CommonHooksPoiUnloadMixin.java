package com.axalotl.fabrolia.neoforge.mixin.world;

import com.axalotl.fabrolia.common.utils.FabroliaPoiLoadGate;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.neoforged.neoforge.common.CommonHooks;
import org.spongepowered.asm.mixin.Mixin;

/**
 * Routes NeoForge's {@code CommonHooks#onChunkUnload} (POI flush + section removal)
 * through Fabrolia's POI column fence so concurrent worker unpacking/mutation cannot race it.
 */
@Mixin(CommonHooks.class)
public abstract class CommonHooksPoiUnloadMixin {

    @WrapMethod(method = "onChunkUnload(Lnet/minecraft/world/entity/ai/village/poi/PoiManager;"
            + "Lnet/minecraft/world/level/chunk/ChunkAccess;)V")
    private static void fabrolia$fencePoiUnload(PoiManager poiManager, ChunkAccess chunk,
                                                Operation<Void> original) {
        ((FabroliaPoiLoadGate) poiManager).fabrolia$unloadPoiColumn(
                chunk.getPos().pack(), () -> original.call(poiManager, chunk));
    }
}
