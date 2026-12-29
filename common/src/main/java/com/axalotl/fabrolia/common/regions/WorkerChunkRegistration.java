package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.compat.OtherModOptions;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.jspecify.annotations.Nullable;

/** Keeps island workers away from a FULL chunk that the level has not registered yet. */
public final class WorkerChunkRegistration {

    // Not a field of ServerChunkCacheMixin: Mixin finds instance initialisers by line number, and this one hid them.
    private static final boolean EARLY_FULL = OtherModOptions.modernFixPublishesFullEarly();

    private WorkerChunkRegistration() {
    }

    public static @Nullable ChunkAccess fromHolder(@Nullable ChunkAccess chunk, ChunkStatus status) {
        return EARLY_FULL ? registered(chunk, status) : chunk;
    }

    static @Nullable ChunkAccess registered(@Nullable ChunkAccess chunk, ChunkStatus status) {
        // ModernFix completes FULL before post-load. A worker writing there would lose scheduled
        // ticks. The fluid container is installed last; an older chunk at this position doesn't count.
        if (status == ChunkStatus.FULL && chunk instanceof LevelChunk full
                && Thread.currentThread() instanceof RegionWorkerThread) {
            var fluids = (LevelTicksIslandAccess<?>) full.getLevel().getFluidTicks();
            if (fluids.fabrolia$allContainers().get(full.getPos().pack()) != full.getFluidTicks()) return null;
        }
        return chunk;
    }
}
