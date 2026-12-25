package com.axalotl.fabrolia.common.regions;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.phys.Vec3;

/**
 * Clock-domain ownership of a player's warden warning cooldown ({@code WardenSpawnTracker}).
 * Records the warning shrieker's clock and stamp so cross-island readers measure the 200-tick
 * cooldown in the arming clock (bounded by {@link #PLAYER_TICK_BOUND} player ticks), falling back
 * to vanilla's counter whenever the record is absent or unreadable.
 */
public final class WardenWarningClock {

    public static final int COOLDOWN_TICKS = 200;
    public static final long UNREADABLE = -1L;

    /** Arming clock and stamp ({@code domain == null} means the level's wall counter). */
    public record Arm(ServerLevel level, EpochDomain domain, IslandRegistry.PIsland owner, long stamp) {}

    public interface Tracked {
        Arm fabrolia$warningArm();
    }

    private static final ThreadLocal<Arm> WARNING = new ThreadLocal<>();

    private WardenWarningClock() {}

    /** Arming clock for a shrieker at {@code pos}, or null when async islands are off. */
    public static Arm clockAt(ServerLevel level, BlockPos pos) {
        RegionizedServer rs = RegionScheduler.forLevel(level);
        if (rs == null) return null;
        EpochDomain d = VibrationDomains.islandDomainAt(rs, Vec3.atCenterOf(pos));
        if (d == null) return new Arm(level, null, null, IslandClock.wallTime(level));
        IslandRegistry.PIsland owner = d.owner;
        return new Arm(level, d, owner, VibrationDomains.domainNow(owner.logicalTick, d.unitGameTime));
    }

    public static Arm beginWarning(Arm clock) {
        Arm previous = WARNING.get();
        WARNING.set(clock);
        return previous;
    }

    public static void endWarning(Arm previous) {
        if (previous == null) WARNING.remove();
        else WARNING.set(previous);
    }

    public static Arm currentWarning() {
        return WARNING.get();
    }

    /**
     * Ticks elapsed since {@code arm} as seen by {@code reader}, or {@link #UNREADABLE}.
     * Same-clock readers include the tick in progress; foreign readers count only completed ticks.
     * Deviation: a foreign reader may see a cooldown end one arming-clock tick late, never in the re-arming tick.
     */
    public static long elapsed(Arm arm, Arm reader) {
        if (arm == null) return UNREADABLE;
        boolean sameClock = reader != null && reader.level() == arm.level() && reader.domain() == arm.domain();
        long now;
        if (arm.domain() == null) {
            // Wall counter advances at tick head, so foreign readers subtract 1 tick.
            now = IslandClock.wallTime(arm.level()) - (sameClock ? 0L : 1L);
        } else {
            IslandRegistry.PIsland owner = arm.owner();
            if (owner == null || owner.retired || arm.domain().owner != owner) return UNREADABLE;
            now = sameClock
                    ? VibrationDomains.domainNow(owner.logicalTick, arm.domain().unitGameTime)
                    : owner.logicalTick;
        }
        long elapsed = now - arm.stamp();
        return elapsed < 0 ? UNREADABLE : elapsed;
    }

    /** Upper bound in the player's own ticks so a stalled arming island cannot hold cooldown forever. */
    public static final int PLAYER_TICK_BOUND = 2 * COOLDOWN_TICKS;

    public static boolean onCooldown(long elapsed, int cooldownTicks, int ticksSinceLastWarning) {
        return elapsed == UNREADABLE
                ? cooldownTicks > 0
                : elapsed < COOLDOWN_TICKS && ticksSinceLastWarning < PLAYER_TICK_BOUND;
    }
}
