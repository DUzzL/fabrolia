package com.axalotl.fabrolia.common.mixin.server;

import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.SimulationChunkTracker;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Exposes {@code simulationChunkTracker} so {@code ChunkMapMixin.<init>} can bind its ChunkMap back-ref. */
@Mixin(DistanceManager.class)
public interface DistanceManagerAccessor {
    @Accessor("simulationChunkTracker")
    SimulationChunkTracker fabrolia$simulationChunkTracker();
}
