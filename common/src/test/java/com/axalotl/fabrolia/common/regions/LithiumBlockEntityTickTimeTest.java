package com.axalotl.fabrolia.common.regions;

import net.caffeinemc.mods.lithium.common.block.entity.TickingBlockEntityWrapper;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Executing test of the Lithium 0.27 tick-time mirror (LITHIUM-264.md): Fabrolia's block-entity
 * pass writes the pass's game time on a Lithium ticker wrapper right before its {@code tick()},
 * as Lithium's own {@code Level.tickBlockEntities} hook does, and only when the wrapper ticks.
 */
class LithiumBlockEntityTickTimeTest {

    /** A ticker with Lithium's wrapper interface (in game: LevelChunk$RebindableTickingBlockEntityWrapper). */
    private static final class WrapperTicker implements TickingBlockEntity, TickingBlockEntityWrapper {
        long lastTickTime = -7L;
        long seenAtTick = Long.MIN_VALUE;
        int ticks;

        @Override public void tick() {
            ticks++;
            seenAtTick = lastTickTime;
        }
        @Override public boolean isRemoved() { return false; }
        @Override public BlockPos getPos() { return new BlockPos(1, 64, 1); }
        @Override public String getType() { return "test:wrapper"; }
        @Override public void lithium$setLastTickTime(long time) { lastTickTime = time; }
        @Override public long lithium$getLastTickTime() { return lastTickTime; }
        @Override public void lithium$startSleeping() { }
        @Override public boolean lithium$isSleeping() { return false; }
        @Override public void lithium$stopSleeping() { }
    }

    private static final class PlainTicker implements TickingBlockEntity {
        int ticks;
        @Override public void tick() { ticks++; }
        @Override public boolean isRemoved() { return false; }
        @Override public BlockPos getPos() { return new BlockPos(2, 64, 1); }
        @Override public String getType() { return "test:plain"; }
    }

    private static void pass(IslandBlockEntityTicks.ChunkTickGate gate, TickingBlockEntity... tickers) {
        IslandBlockEntityTicks.tickMerged(null, List.of(List.of(tickers)), new ArrayDeque<>(), gate, null, null);
    }

    @Test
    void lithiumIsOnTheTestClasspath() {
        assertTrue(LithiumBlockEntityTickTime.PRESENT);
    }

    @Test
    void stampsThePassTimeBeforeTheTick() {
        WrapperTicker w = new WrapperTicker();
        PlainTicker p = new PlainTicker();
        pass(IslandBlockEntityTicks.ChunkTickGate.forTest(key -> true, 1234L), p, w);
        assertEquals(1, w.ticks);
        assertEquals(1, p.ticks);
        assertEquals(1234L, w.seenAtTick, "the wrapper must carry the pass time when it ticks");
        assertEquals(1234L, w.lithium$getLastTickTime());
    }

    @Test
    void noStampWhenTheChunkDoesNotTick() {
        WrapperTicker w = new WrapperTicker();
        pass(IslandBlockEntityTicks.ChunkTickGate.forTest(key -> false, 1234L), w);
        assertEquals(0, w.ticks);
        assertEquals(-7L, w.lithium$getLastTickTime(), "Lithium stamps only wrappers whose tick() is called");
    }

    @Test
    void noStampWithoutAPassTime() {
        WrapperTicker w = new WrapperTicker();
        pass(IslandBlockEntityTicks.ChunkTickGate.forTest(key -> true, LithiumBlockEntityTickTime.NONE), w);
        assertEquals(1, w.ticks);
        assertEquals(-7L, w.lithium$getLastTickTime());
    }

    @Test
    void laterPassesOverwrite() {
        WrapperTicker w = new WrapperTicker();
        pass(IslandBlockEntityTicks.ChunkTickGate.forTest(key -> true, 10L), w);
        pass(IslandBlockEntityTicks.ChunkTickGate.forTest(key -> true, 11L), w);
        assertEquals(11L, w.seenAtTick);
        assertEquals(2, w.ticks);
    }
}
