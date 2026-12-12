package com.axalotl.fabrolia.common.regions;

import net.minecraft.world.level.block.entity.TickingBlockEntity;

/**
 * Lithium 0.27 compatibility: the tick time of a block-entity ticker wrapper.
 *
 * <p>Lithium 0.27 ({@code world.block_entity_ticking.sleeping}) keeps {@code lastTickTime} on
 * {@code LevelChunk$RebindableTickingBlockEntityWrapper}. Its {@code LevelMixin} writes it inside
 * {@code Level.tickBlockEntities}: the level's {@code getGameTime()} read at the head of the pass,
 * stored on each wrapper right before its {@code tick()} call, sleeping or not. Its hopper mixin
 * copies it into a receiving hopper's {@code tickedGameTime} in {@code ejectItems}, which
 * decides the receiver's cooldown ({@code 8 - k}, vanilla {@code tryMoveInItem}).
 *
 * <p>Fabrolia's partitioned and island block-entity passes call {@code tick()} directly, so that
 * hook never runs and the value stays 0: a sleeping receiver that ticks before its sender got
 * cooldown 8 instead of 7 (fixture {@code lith_hopper}, LITHIUM-264.md). {@link #stamp} mirrors the
 * write at the same point of the pass with the pass's game time, read once per pass on the thread
 * that ticks it: the island's clock on an island unit, Main's game time on Main. That is the clock
 * the pass's hoppers stamp their own {@code tickedGameTime} with, which {@code k} compares.
 *
 * <p>Without Lithium (or with its sleeping option off) the interface is absent or not applied, and
 * {@link #stamp} does nothing.
 */
public final class LithiumBlockEntityTickTime {
    /** "No pass time": the gate was built without one (tests); nothing is stamped. */
    public static final long NONE = Long.MIN_VALUE;
    static final boolean PRESENT = present();

    private LithiumBlockEntityTickTime() {}

    private static boolean present() {
        try {
            Class<?> wrapper = Class.forName("net.caffeinemc.mods.lithium.common.block.entity.TickingBlockEntityWrapper",
                    false, LithiumBlockEntityTickTime.class.getClassLoader());
            // A Lithium without the 0.27 setter keeps the unstamped behaviour instead of failing in the pass.
            wrapper.getMethod("lithium$setLastTickTime", long.class);
            return true;
        } catch (ClassNotFoundException | NoSuchMethodException | LinkageError absent) {
            return false;
        }
    }

    /** Right before {@code ticker.tick()} in the block-entity pass of {@code gate}. */
    static void stamp(TickingBlockEntity ticker, IslandBlockEntityTicks.ChunkTickGate gate) {
        if (PRESENT) {
            Lithium.stamp(ticker, gate);
        }
    }

    /** At the quiescent ownership cut, before the new owner can tick this hopper. */
    static void clearHopperVisit(Object hopper) {
        if (PRESENT) {
            Lithium.clearHopperVisit(hopper);
        }
    }

    /** Loaded only when Lithium is present. */
    private static final class Lithium {
        static void clearHopperVisit(Object hopper) {
            if (hopper instanceof net.caffeinemc.mods.lithium.common.block.entity.SleepingBlockEntity sleeping) {
                var wrapper = sleeping.lithium$getTickWrapper();
                if (wrapper != null) {
                    // An equal or later timestamp from the old owner is not a visit in the new pass.
                    wrapper.lithium$setLastTickTime(NONE);
                }
            }
        }

        static void stamp(TickingBlockEntity ticker, IslandBlockEntityTicks.ChunkTickGate gate) {
            if (ticker instanceof net.caffeinemc.mods.lithium.common.block.entity.TickingBlockEntityWrapper wrapper) {
                long passTime = gate.passTime();
                if (passTime != NONE) {
                    wrapper.lithium$setLastTickTime(passTime);
                }
            }
        }
    }
}
