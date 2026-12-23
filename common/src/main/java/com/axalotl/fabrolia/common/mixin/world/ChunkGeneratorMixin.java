package com.axalotl.fabrolia.common.mixin.world;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import org.spongepowered.asm.mixin.Mixin;

/** Two islands that search at once must not both get a map to the same structure that no map shows yet. */
@Mixin(ChunkGenerator.class)
public abstract class ChunkGeneratorMixin {
    @WrapMethod(method = "tryAddReference")
    private static boolean fabrolia$takeOnce(StructureManager manager, StructureStart start,
                                             Operation<Boolean> original) {
        synchronized (start) {
            return original.call(manager, start);
        }
    }
}
