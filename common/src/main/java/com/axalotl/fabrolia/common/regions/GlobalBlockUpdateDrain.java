package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.level.ChunkHolder;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Main's pass over vanilla's global block-update set ({@code ServerChunkCache.broadcastChangedChunks}).
 *
 * <p>Publishing a holder reads its chunk's block states and block-entity map without the holder monitor,
 * so Main may publish an island-owned holder only under that island's claim. Ticking islands publish at
 * their own chunk slot ({@code fabrolia$flushIslandBlockUpdates}) so updates leave on the island's clock;
 * Main hands off to them and only publishes directly under a non-blocking claim when the server is frozen
 * or the island has not reached its slot for two periods.
 */
public final class GlobalBlockUpdateDrain {

    /** Level-side operations for one pass; {@link #drain} holds the policy. */
    public interface Lane<H, I> {
        /** Live island whose units may write this holder's chunk, or {@code null} for Main's lane. */
        I writer(H holder);

        boolean mainHolds(I island);

        /** {@code true} while the island publishes its own holders at its chunk slot. */
        default boolean publishesAtOwnSlot(I island) {
            return false;
        }

        /** Non-blocking claim; {@code false} means the island is busy and nothing is owned. */
        boolean tryClaim(I island);

        void release(I island);

        void handOff(I island, H holder);

        void publish(H holder);
    }

    private GlobalBlockUpdateDrain() {}

    /** Physical Main, inside the level's chunk-source tick. */
    public static void drainLevel(RegionizedServer runtime, List<ChunkHolder> snapshot, Consumer<ChunkHolder> publish) {
        drain(snapshot, new LevelLane(runtime, publish));
    }

    public static <H, I> void drain(List<H> snapshot, Lane<H, I> lane) {
        Map<I, List<H>> byIsland = null;
        for (H holder : snapshot) {
            I island = lane.writer(holder);
            if (island == null) {
                lane.publish(holder);
                continue;
            }
            if (byIsland == null) byIsland = new IdentityHashMap<>();
            byIsland.computeIfAbsent(island, k -> new ArrayList<>()).add(holder);
        }
        if (byIsland == null) return;
        for (Map.Entry<I, List<H>> entry : byIsland.entrySet()) {
            I island = entry.getKey();
            List<H> holders = entry.getValue();
            if (lane.mainHolds(island)) {
                for (H holder : holders) lane.publish(holder);
                continue;
            }
            if (lane.publishesAtOwnSlot(island) || !lane.tryClaim(island)) {
                for (H holder : holders) lane.handOff(island, holder);
                continue;
            }
            Throwable failure = null;
            try {
                for (H holder : holders) lane.publish(holder);
            } catch (Throwable thrown) {
                failure = thrown;
            } finally {
                try {
                    lane.release(island);
                } catch (Throwable cleanup) {
                    if (failure == null) failure = cleanup;
                    else failure.addSuppressed(cleanup);
                }
            }
            if (failure != null) FailStops.<RuntimeException>rethrow(failure);
        }
    }

    private record LevelLane(RegionizedServer runtime, Consumer<ChunkHolder> publisher)
            implements Lane<ChunkHolder, IslandRegistry.PIsland> {
        @Override
        public IslandRegistry.PIsland writer(ChunkHolder holder) {
            if (runtime == null || !runtime.asyncActive) return null;
            IslandRegistry.PIsland owner = runtime.islandOwnerOfChunk(holder.getPos().pack());
            return owner == null || owner.retired ? null : owner;
        }

        @Override
        public boolean mainHolds(IslandRegistry.PIsland island) {
            return runtime.currentThreadHoldsAllClaims() || IslandCommands.mainHolds(island);
        }

        @Override
        public boolean publishesAtOwnSlot(IslandRegistry.PIsland island) {
            var server = runtime.level.getServer();
            // Frozen: units are gated at submit, and vanilla's frozen tick still broadcasts.
            if (server == null || !server.tickRateManager().runsNormally()) return false;
            long slot = island.blockUpdateSlotNanos;
            if (slot == 0L) return false;
            long period = TemporalControl.effectiveTargetNanos(runtime, island);
            CrossDimLinks.Coupling coupling = island.crossDimCoupling;
            if (coupling != null && coupling.sharedTargetNanos > period) {
                period = coupling.sharedTargetNanos;
            }
            // Two periods tolerate one late unit; older means HOLD/fence stalled the slot, so Main publishes.
            return System.nanoTime() - slot < 2 * period;
        }

        /** Yields to a queued unit on both sides of the CAS so Main cannot starve the island's timeline. */
        @Override
        public boolean tryClaim(IslandRegistry.PIsland island) {
            if (island.submitQueued.get()) return false;
            if (!IslandCommands.tryMainClaim(island, "bcastDrain")) return false;
            if (island.submitQueued.get()) {
                IslandCommands.mainRelease(island);
                return false;
            }
            return true;
        }

        @Override
        public void release(IslandRegistry.PIsland island) {
            IslandCommands.mainRelease(island);
        }

        @Override
        public void handOff(IslandRegistry.PIsland island, ChunkHolder holder) {
            island.pendingBlockUpdates.add(holder);
        }

        @Override
        public void publish(ChunkHolder holder) {
            publisher.accept(holder);
        }
    }
}
