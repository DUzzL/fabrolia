package com.axalotl.fabrolia.common.regions;

import net.minecraft.world.level.block.entity.TickingBlockEntity;

/**
 * Lithium 0.27 sleeping-block-entity compatibility.
 *
 * <p>Lithium's {@code LevelMixin} stamps {@code lastTickTime} on each block-entity wrapper in
 * {@code Level.tickBlockEntities} so sleeping hoppers compute cooldown {@code 8 - k} in
 * {@code ejectItems}. Because Fabrolia's block-entity passes invoke {@code tick()} directly,
 * {@link #stamp} mirrors that write with the pass's clock; no-op when Lithium is absent.
 */
public final class LithiumBlockEntityTickTime {
    /** Sentinel meaning no pass time (tests); nothing is stamped. */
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
        if (hopper instanceof HopperClockHeal searches) {
            // Even an equal stamp can hide movement during the new owner's pre-tick head.
            searches.fabrolia$healSearchStamps(NONE);
        }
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
