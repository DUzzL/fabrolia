package com.axalotl.fabrolia.common.regions;

import it.unimi.dsi.fastutil.shorts.ShortList;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runs {@code LevelChunk.postProcessGeneration} under the chunk's island claim because it mutates
 * section counters and block-entity maps in this chunk and its neighbours. Unlike vanilla (which
 * runs it before ticking and sending), Main never blocks on a ticking island: deferred work runs
 * once the tick ends and sets {@code UPDATE_CLIENTS} so already-sent chunks update clients.
 */
public final class ChunkPostProcessing {

    private static final Logger LOGGER = LoggerFactory.getLogger(ChunkPostProcessing.class);
    private static final String CLAIM_SITE = "new chunk";

    /** Main-confined: the running work comes after its chunk was sent. */
    private static boolean late;

    private ChunkPostProcessing() {
    }

    /** {@code work} is vanilla's method for this chunk; it does nothing when it runs a second time. */
    public static void run(ServerLevel level, LevelChunk chunk, Runnable work) {
        IslandRegistry.PIsland island = isDone(chunk) ? null : islandOf(level, chunk.getPos().pack());
        if (island == null || !level.getServer().isSameThread()
                || IslandCommands.mainHolds(island) || IslandCommands.mainFenceOwns(island)
                || RegionScheduler.forLevel(level).currentThreadHoldsAllClaims()) {
            work.run();
        } else if (IslandCommands.tryMainClaim(island, CLAIM_SITE)) {
            try {
                work.run();
            } finally {
                IslandCommands.mainRelease(island);
            }
        } else {
            RegionScheduler.publishMainTracking(level.getServer(), new Late(level, chunk, work, System.nanoTime()));
        }
    }

    /** Vanilla does not tell the clients about these changes, because they get the chunk afterwards. */
    public static int updateFlags(int flags) {
        return late ? flags | Block.UPDATE_CLIENTS : flags;
    }

    /** A chunk that was saved before has usually nothing left to do. */
    static boolean isDone(LevelChunk chunk) {
        if (!chunk.pendingBlockEntities.isEmpty() || chunk.getUpgradeData() != UpgradeData.EMPTY) return false;
        for (ShortList section : chunk.getPostProcessing()) {
            if (section != null && !section.isEmpty()) return false;
        }
        return true;
    }

    private static IslandRegistry.PIsland islandOf(ServerLevel level, long chunkKey) {
        RegionizedServer runtime = RegionScheduler.forLevel(level);
        return runtime == null || !runtime.asyncActive ? null : runtime.islandOwnerOfChunk(chunkKey);
    }

    private record Late(ServerLevel level, LevelChunk chunk, Runnable work, long publishedNanos)
            implements RegionScheduler.MainTrackingPublication {

        @Override
        public IslandRegistry.PIsland claimOwner() {
            return islandOf(level, chunk.getPos().pack());
        }

        @Override
        public void run() {
            // A chunk that is gone was saved with this work; it does it when it is loaded again.
            if (level.getChunkSource().getChunkNow(chunk.getPos().x(), chunk.getPos().z()) != chunk) return;
            VanillaOutcome<Void> outcome = new VanillaOutcome<>();
            boolean outer = late;
            late = true;
            try {
                outcome.run(work);
            } finally {
                late = outer;
            }
            // In vanilla the exception ends in the future of the chunk, which nobody asks.
            if (outcome.failure() != null) {
                LOGGER.error("Failed to finish the generation of chunk {}", chunk.getPos(), outcome.failure());
            }
        }

        @Override
        public void cancelUnrun() {
        }
    }
}
