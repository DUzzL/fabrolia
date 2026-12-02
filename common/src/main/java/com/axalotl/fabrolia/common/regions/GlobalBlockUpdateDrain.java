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
 * <p>Publishing a holder ({@code ChunkHolder.broadcastChanges}) reads its chunk: block states and the
 * block-entity map ({@code Level.getBlockEntity}, which may also create a missing entity). An island
 * unit writes the chunks of its cells without the holder monitor, so Main may publish such a holder
 * only while it holds that island's claim; reading it beside a running unit raced the unit's own
 * block-entity map writes (2026-10-06 production crash: a piston block event rehashed the map while
 * Main read it).
 *
 * <p>Holders on Main's lane (no live island owner) are published in place. An island that is ticking
 * publishes its own holders at its chunk slot ({@code fabrolia$flushIslandBlockUpdates}, vanilla's
 * {@code broadcastChangedChunks} position in the island's tick), so its block changes leave on the
 * island's clock: one island tick after the block-event packets of the tick that made them. Main's
 * pass runs at Main's phase, between two units of the island, and would send them up to a tick early;
 * a client that simulates a piston from its block event then gets the final block before its own
 * animation has finished pushing. Main therefore only hands such holders over. It publishes an
 * island's holders itself, under one non-blocking claim, when the island is not publishing: the
 * server is frozen (units are gated, vanilla's frozen tick still broadcasts), or the island's last
 * slot is more than two of its tick periods old (no unit yet, a scheduled-tick HOLD, a fence). The
 * global token stays in the set, so a later pass retries a holder whose island stops or retires
 * before publishing it.
 */
public final class GlobalBlockUpdateDrain {

    /** The level-side operations one pass needs; {@link #drain} holds the policy. */
    public interface Lane<H, I> {
        /** Live island whose units may write this holder's chunk, or {@code null} for Main's lane. */
        I writer(H holder);

        boolean mainHolds(I island);

        /**
         * {@code true} while the island's own units publish its holders at their chunk slot; Main
         * then hands over instead of publishing at its own phase.
         */
        default boolean publishesAtOwnSlot(I island) {
            return false;
        }

        /** Non-blocking claim; {@code false} means the island is busy and nothing is owned. */
        boolean tryClaim(I island);

        void release(I island);

        /** The island publishes this holder at its next chunk slot. */
        void handOff(I island, H holder);

        void publish(H holder);
    }

    private GlobalBlockUpdateDrain() {}

    /** Physical Main, inside the level's chunk-source tick. */
    public static void drainLevel(RegionizedServer runtime, List<ChunkHolder> snapshot,
                                  Consumer<ChunkHolder> publish) {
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
            // Same rule as the blockChanged hint: a retired owner leaves Main as publisher.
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
            // No slot yet: nothing has established this island's publication clock.
            if (slot == 0L) return false;
            long period = TemporalControl.effectiveTargetNanos(runtime, island);
            CrossDimLinks.Coupling coupling = island.crossDimCoupling;
            if (coupling != null && coupling.sharedTargetNanos > period) {
                period = coupling.sharedTargetNanos;
            }
            // Main's pass falls anywhere inside the island's period, so a live island's slot is
            // at most one period old here; the second period tolerates one late unit. Older than
            // that the island is not reaching its slot (a HOLD skips it, a fence stops units)
            // and Main's pass is the fallback publisher.
            return System.nanoTime() - slot < 2 * period;
        }

        /**
         * Opportunistic, so it yields to a queued unit on both sides of the CAS (the
         * incremental-save rule, {@code ChunkMapMixin.fabrolia$ownerSafeIncrementalSave}):
         * winning the queue→claim gap repeatedly would stall the island's timeline.
         */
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
