package com.axalotl.fabrolia.common.mixin.world;

import com.axalotl.fabrolia.common.regions.TickDomains;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Packs pending block/fluid ticks against the container's tagged clock domain rather than the wall clock
 * so saved delays remain accurate when an island's logical clock diverges from wall time. Basis lookup and
 * serialization run atomically under the retag exclusion ({@link TickDomains#packTicksConsistent}).
 */
@Mixin(SerializableChunkData.class)
public abstract class SerializableChunkDataMixin {

    @WrapOperation(method = "copyOf",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/chunk/ChunkAccess;getTicksForSerialization(J)Lnet/minecraft/world/level/chunk/ChunkAccess$PackedTicks;"))
    private static ChunkAccess.PackedTicks fabrolia$packTicksConsistent(ChunkAccess self, long wall,
                                                                        Operation<ChunkAccess.PackedTicks> original,
                                                                        ServerLevel level, ChunkAccess chunk) {
        return TickDomains.packTicksConsistent(level, chunk, wall,
                basis -> original.call(self, basis));
    }
}
