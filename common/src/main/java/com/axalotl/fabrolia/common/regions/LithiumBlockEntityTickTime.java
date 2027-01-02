package com.axalotl.fabrolia.common.regions;

import net.minecraft.world.level.block.entity.TickingBlockEntity;

import java.lang.invoke.VarHandle;
import java.util.concurrent.atomic.AtomicInteger;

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

    private static final AtomicInteger VERIFIED = new AtomicInteger();

    private LithiumBlockEntityTickTime() {}

    /** Only the audited composed wrapper receives this marker. */
    public interface Verified {}

    public interface Ticker {
        Visit fabrolia$sleepVisit();
        void fabrolia$sleepVisit(Visit visit);
    }

    public static void verifiedComponent(int bit) {
        VERIFIED.getAndAccumulate(bit, (known, component) -> known | component);
    }

    public static boolean sleepingTickerSkipAvailable() {
        return VERIFIED.get() == 7;
    }

    static boolean canOmit(TickingBlockEntity ticker) {
        return isSleeping(ticker) && !ticker.isRemoved();
    }

    static boolean isSleeping(TickingBlockEntity ticker) {
        return ticker instanceof Verified
                && ((net.caffeinemc.mods.lithium.common.block.entity.TickingBlockEntityWrapper) ticker).lithium$isSleeping();
    }

    static void defer(TickingBlockEntity ticker, BlockEntityTickerList.SleepState state, long sequence) {
        Ticker target = (Ticker) ticker;
        Visit visit = target.fabrolia$sleepVisit();
        if (visit != null && visit.state == state && visit.sequence == sequence) {
            if (!visit.deferred) {
                visit.floor = state.serial;
                visit.deferred = true;
            }
        } else {
            materialize(target, visit);
            target.fabrolia$sleepVisit(new Visit(state, sequence));
        }
    }

    public static long readVisit(long raw, Ticker ticker) {
        Visit visit = ticker.fabrolia$sleepVisit();
        if (visit == null || !visit.deferred) return raw;
        long serial = visit.state.visited(visit.sequence);
        return serial <= visit.floor ? raw
                : serial == visit.state.serial ? visit.state.latestTime : visit.state.previousTime;
    }

    public static void explicitVisit(Ticker ticker) {
        Visit visit = ticker.fabrolia$sleepVisit();
        if (visit != null && visit.deferred) {
            visit.floor = Math.max(visit.floor, visit.state.visited(visit.sequence));
        }
    }

    public static void wake(Ticker ticker) {
        VarHandle.fullFence();
        Visit visit = ticker.fabrolia$sleepVisit();
        if (visit == null || !visit.deferred) return;
        materialize(ticker, visit);
        visit.state.wakes.incrementAndGet();
        visit.state.signal(visit.sequence);
    }

    static void removed(TickingBlockEntity ticker) {
        if (ticker instanceof Verified) {
            Ticker target = (Ticker) ticker;
            Visit visit = target.fabrolia$sleepVisit();
            if (visit == null) return;
            materialize(target, visit);
            target.fabrolia$sleepVisit(null);
        }
    }

    private static void materialize(Ticker ticker, Visit visit) {
        if (visit != null && visit.deferred) {
            var wrapper = (net.caffeinemc.mods.lithium.common.block.entity.TickingBlockEntityWrapper) ticker;
            long time = wrapper.lithium$getLastTickTime();
            visit.deferred = false;
            wrapper.lithium$setLastTickTime(time);
        }
    }

    public static final class Visit {
        private final BlockEntityTickerList.SleepState state;
        private final long sequence;
        private long floor;
        private volatile boolean deferred = true;

        private Visit(BlockEntityTickerList.SleepState state, long sequence) {
            this.state = state;
            this.sequence = sequence;
            floor = state.serial;
        }
    }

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
