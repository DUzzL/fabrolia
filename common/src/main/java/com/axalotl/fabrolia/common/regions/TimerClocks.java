package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.mixin.timer.AnimalMakeLoveTimerAccessor;
import com.axalotl.fabrolia.common.mixin.timer.BeePollinateGoalTimerAccessor;
import com.axalotl.fabrolia.common.mixin.timer.BeeValidateFlowerGoalTimerAccessor;
import com.axalotl.fabrolia.common.mixin.timer.BeeValidateHiveGoalTimerAccessor;
import com.axalotl.fabrolia.common.mixin.timer.BehaviorTimerAccessor;
import com.axalotl.fabrolia.common.mixin.timer.BrainTimerAccessor;
import com.axalotl.fabrolia.common.mixin.timer.CopperGolemTimerAccessor;
import com.axalotl.fabrolia.common.mixin.timer.DoNothingTimerAccessor;
import com.axalotl.fabrolia.common.mixin.timer.GateBehaviorTimerAccessor;
import com.axalotl.fabrolia.common.mixin.timer.GiveGiftToHeroTimerAccessor;
import com.axalotl.fabrolia.common.mixin.timer.HarvestFarmlandTimerAccessor;
import com.axalotl.fabrolia.common.mixin.timer.LivingEntityTimerAccessor;
import com.axalotl.fabrolia.common.mixin.timer.LongJumpToRandomPosTimerAccessor;
import com.axalotl.fabrolia.common.mixin.timer.MeleeAttackGoalTimerAccessor;
import com.axalotl.fabrolia.common.mixin.timer.MobTimerAccessor;
import com.axalotl.fabrolia.common.mixin.timer.NearestBedSensorTimerAccessor;
import com.axalotl.fabrolia.common.mixin.timer.PathNavigationTimerAccessor;
import com.axalotl.fabrolia.common.mixin.timer.PatrolGoalTimerAccessor;
import com.axalotl.fabrolia.common.mixin.timer.PrepareRamNearestTargetTimerAccessor;
import com.axalotl.fabrolia.common.mixin.timer.ServerPlayerTimerAccessor;
import com.axalotl.fabrolia.common.mixin.timer.SleepInBedTimerAccessor;
import com.axalotl.fabrolia.common.mixin.timer.TrialSpawnerStateDataTimerAccessor;
import com.axalotl.fabrolia.common.mixin.timer.UseBonemealTimerAccessor;
import com.axalotl.fabrolia.common.mixin.timer.VillagerMakeLoveTimerAccessor;
import com.axalotl.fabrolia.common.mixin.timer.VillagerTimerAccessor;
import com.axalotl.fabrolia.common.mixin.timer.WorkAtPoiTimerAccessor;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import it.unimi.dsi.fastutil.longs.Long2LongMap;
import it.unimi.dsi.fastutil.objects.Object2LongMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.NeutralMob;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.behavior.Behavior;
import net.minecraft.world.entity.ai.behavior.BehaviorControl;
import net.minecraft.world.entity.ai.behavior.GateBehavior;
import net.minecraft.world.entity.ai.behavior.WorkAtPoi;
import net.minecraft.world.entity.ai.goal.GoalSelector;
import net.minecraft.world.entity.ai.goal.WrappedGoal;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.MemorySlot;
import net.minecraft.world.entity.ai.sensing.NearestBedSensor;
import net.minecraft.world.entity.ai.sensing.Sensor;
import net.minecraft.world.entity.animal.camel.Camel;
import net.minecraft.world.entity.animal.golem.CopperGolem;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.level.block.entity.trialspawner.TrialSpawner;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;

/**
 * Clock-domain ownership of ABSOLUTE TIMERS in entities and block entities
 * (timer clock fix, 2026-11-01) — the entity/block-entity sibling of the
 * scheduled-tick rebase ({@link TickDomains}).
 *
 * <p>THE DEFECT. Vanilla stores some timers as an absolute game time: trial
 * spawner {@code cooldown_ends_at}, neutral-mob {@code anger_end_time},
 * villager {@code last_slept} and restock times, brain behaviour end times and
 * the brain's schedule check. One
 * clock, so "remaining = stamp - now" is stable. Under async islands each
 * island reads its own clock L, and an area changes clock when islands merge
 * (the survivor keeps its own L), when it loads again into a new island (born
 * at the wall time W) or into another island, and when an entity is copied to
 * another dimension. Only scheduled ticks and torch history were rebased, so
 * every such timer ended early or late by the clock gap (measured: a 60 s
 * trial-spawner cooldown ended after 125 s on a merge into an island 65 s
 * behind, and after 2.6 s on a reload; docs/FARM-CLOCK-REVIEW-2026-11-01.md).
 *
 * <p>THE FIX. Every entity and the stamped block entities carry the clock
 * their timers are expressed in (the "basis": an island, or null for W).
 * <ul>
 *   <li>Saved data is in W, as vanilla's saves are: {@code saveWithoutId} /
 *       {@code saveAdditional} shift the timers to W for the write and back
 *       (the owner or a claim holder saves, so the island cannot observe it);
 *       a load sets the basis to W.</li>
 *   <li>A region that changes domain moves its timers with its scheduled
 *       ticks, in the same safe point and by the same "now" values
 *       ({@link #rebaseRegion}).</li>
 *   <li>Before an entity ticks (and before a stamped block entity reads its
 *       timers) the basis is compared with the clock this thread reads
 *       ({@link #currentBasis}, the rule of {@link IslandClock#contextTime});
 *       on a mismatch the timers move to it. This covers entities that entered
 *       a region under another clock and ticks Fabrolia runs on Main.</li>
 * </ul>
 * A shift keeps "remaining = stamp - now" exactly; unset sentinels never move,
 * and a shift into the past stops just above the sentinel (an expired timer
 * stays expired). Nothing moves between W and an island that is only late: what
 * it stamps is the tick of the world, as in vanilla ({@link #delta}).
 *
 * <p>Deviations (release notes): saves made before this fix hold island-clock
 * values, which load as W once (those timers end early once); an island-head
 * datapack that compares {@code /data} timers (W) with {@code time query
 * gametime} (island clock) is off by the gap of an overloaded island; a retired island in a basis is read as its
 * final L plus the wall time since it retired; an entity read by a neighbour
 * between a clock change and its own first tick there (outside a region
 * rebase) reads the old clock once. Goal, navigation and behaviour throttles
 * held in fields move with the entity ({@link #shiftEntity}: melee check, path
 * recompute and stuck timeout, patrol cooldown, bee validation and unreachable
 * flowers, farmer/sleep/gift/breeding/bone meal/long jump/ram/idle behaviours,
 * kinetic weapon hits). Throttles held in vanilla lambdas are out of reach:
 * AcquirePoi, SetClosestHomeAsWalkTarget, StrollToPoi, StrollToPoiList,
 * StrollAroundPoi and the raider banner cache treat a stamp further ahead than
 * any legal one as due ({@link #healFutureStart}), and one moved into the past
 * only makes the next check come early once; TryFindLand, TryFindLandNearLiquid
 * and TryFindLiquid rewrite their stamp on the first blocked call (at most one
 * cooldown late). Potent sulfur's
 * eruption time is read only on clients. Vault, brushable blocks, Lithium
 * hopper sleep, vibrations, warden warnings and torch history keep their own
 * fixes and are not touched here. Players carry the last hit they took, the hits of
 * their spear and the time a parrot sat down on their shoulder; one that sat down
 * "in the future" all the same may leave at once ({@link #shoulderStart}).
 */
public final class TimerClocks {

    /** Duck on entities and stamped block entities: the clock their timers are in. */
    public interface Stamped {
        IslandRegistry.PIsland fabrolia$timerBasis();

        void fabrolia$setTimerBasis(IslandRegistry.PIsland basis);

        /** Move every timer by {@code delta}; {@code clamp}: a timer moved into
         *  the past stops just above its sentinel. */
        void fabrolia$shiftTimers(long delta, boolean clamp);
    }

    /** Memories that hold an absolute game time (a holder: entities are built
     *  before the memory registry is bootstrapped). */
    private static final class TimeMemories {
        static final List<MemoryModuleType<Long>> ALL = List.of(
                MemoryModuleType.HEARD_BELL_TIME,
                MemoryModuleType.CANT_REACH_WALK_TARGET_SINCE,
                MemoryModuleType.LAST_SLEPT,
                MemoryModuleType.LAST_WOKEN,
                MemoryModuleType.LAST_WORKED_AT_POI);
    }

    /** {@code Brain.lastScheduleUpdate} before the first schedule check. */
    static final long BRAIN_SCHEDULE_UNSET = -9999L;

    /** Never a sentinel: every value is a time. */
    static final long NO_SENTINEL = Long.MIN_VALUE;

    /** {@code LivingEntity.lastKineticHitFeedbackTime}: negative = never hit. */
    static final long KINETIC_FEEDBACK_UNSET = -1L;

    /** Largest lead a legal AcquirePoi start stamp has over "now"
     *  ({@code timestamp + 20 + nextInt(20)}, first stamp {@code now + nextInt(20)}). */
    public static final long ACQUIRE_POI_MAX_LEAD = 40L;
    /** Largest lead of a legal AcquirePoi retry ({@code currentDelay <= 400}). */
    public static final long ACQUIRE_POI_RETRY_MAX_LEAD = 400L;
    /** SetClosestHomeAsWalkTarget: throttle {@code now + nextInt(20)}, cache
     *  entries {@code throttle + 40}. */
    public static final long HOME_SEARCH_MAX_LEAD = 20L;
    public static final long HOME_SEARCH_CACHE_MAX_LEAD = 60L;
    /** Raider banner pickup: unreachable until {@code now + 600}. */
    public static final long BANNER_RETRY_MAX_LEAD = 600L;
    /** Villager strolls: next start {@code now + 80} (StrollToPoi),
     *  {@code now + 100} (StrollToPoiList), {@code now + 180} (StrollAroundPoi). */
    public static final long STROLL_TO_POI_MAX_LEAD = 80L;
    public static final long STROLL_TO_POI_LIST_MAX_LEAD = 100L;
    public static final long STROLL_AROUND_POI_MAX_LEAD = 180L;

    private TimerClocks() {}

    // ------------------------------------------------------------ clocks

    /**
     * The clock {@code getGameTime()} answers on this thread: the island whose
     * unit time {@link IslandClock#contextTime} returns, or null (W) for Main,
     * chunk/IO threads, the global domain and domains without a unit yet.
     */
    public static IslandRegistry.PIsland currentBasis() {
        if (!(Thread.currentThread() instanceof RegionWorkerThread w)) return null;
        Region r = w.currentRegion;
        EpochDomain d = r != null ? r.domain : w.currentDomain;
        if (d == null || d.unitGameTime == 0L) return null;
        return d.owner;
    }

    /** What {@code basis} reads now; {@code wall} is the raw counter. */
    static long now(IslandRegistry.PIsland basis, long wall) {
        if (basis == null) return wall;
        if (basis.retired) {
            return basis.logicalTick + Math.max(0L, wall - basis.retiredWallTime);
        }
        return VibrationDomains.domainNow(basis.logicalTick, basis.domain.unitGameTime);
    }

    /**
     * Ticks to add to a timer in {@code from} to express it in {@code to}. An island less than
     * {@link MainClock#OVERLOAD_LAG} ticks behind W is only late: it runs the ticks it has missed one after the
     * other, and what it stamps on the way is the tick that vanilla stamps. Its timers are in W as they are. The
     * two counters differ by one all the time, for as long as only one of the threads has begun the tick; that
     * difference added a tick to a timer, or not, with every change between them.
     */
    static long delta(IslandRegistry.PIsland from, IslandRegistry.PIsland to, long wall) {
        return from == to ? 0L : worldTime(to, wall) - worldTime(from, wall);
    }

    private static long worldTime(IslandRegistry.PIsland basis, long wall) {
        long now = now(basis, wall);
        long behind = wall - now;
        return behind > 0L && behind < MainClock.OVERLOAD_LAG ? wall : now;
    }

    /** Move {@code s} onto the clock this thread reads. */
    public static void ensureCurrent(Stamped s, ServerLevel level) {
        IslandRegistry.PIsland target = currentBasis();
        IslandRegistry.PIsland basis = s.fabrolia$timerBasis();
        if (basis == target) return;
        moveTo(s, target, IslandClock.wallTime(level));
    }

    static void moveTo(Stamped s, IslandRegistry.PIsland target, long wall) {
        moveTo(s, target, wall, false);
    }

    /** {@code merged}: beside the scheduled ticks of a region that goes from one island to another, by the same
     *  difference of the two counters. */
    static void moveTo(Stamped s, IslandRegistry.PIsland target, long wall, boolean merged) {
        IslandRegistry.PIsland basis = s.fabrolia$timerBasis();
        long d = merged && basis != null && target != null
                ? now(target, wall) - now(basis, wall) : delta(basis, target, wall);
        if (d != 0L) s.fabrolia$shiftTimers(d, true);
        s.fabrolia$setTimerBasis(target);
    }

    /**
     * Ticks a save adds to express {@code s}'s timers in W: negative when the
     * basis is ahead of W. Islands are paced by real time, not by W, so an
     * island runs ahead whenever W stops or slows while it keeps ticking (a Main
     * stall, the empty-server pause, an island sprint or a rate above 20); a load
     * reads the written values as W, so a save must write W in both directions.
     * The save shifts forward by {@code d} with {@code clamp} (a timer whose W
     * value would fall on or below its sentinel is written just above it, still
     * expired, never as "unset", "no anger" or "waxed") and back by {@code -d}
     * without it. Exact for every timer whose W value is above its sentinel.
     * Deviation (release notes): a timer stamped on an island ahead of W at an
     * island time whose W equivalent is at or below its sentinel (possible only
     * while W itself is smaller than the gap) is written as {@code floor + 1}
     * and the live value comes back as {@code floor + 1 - d}: still expired, it
     * only reads as more recent than it was.
     */
    public static long toWallForSave(Stamped s, ServerLevel level) {
        return toWallForSave(s.fabrolia$timerBasis(), IslandClock.wallTime(level));
    }

    /** {@link #toWallForSave(Stamped, ServerLevel)} for a basis and the raw wall counter. */
    static long toWallForSave(IslandRegistry.PIsland basis, long wall) {
        return delta(basis, null, wall);
    }

    /** The owner (or claim holder) writes in W without changing the live clock basis. */
    public static void saveInWallTime(Stamped timers, long delta, ValueOutput output, Operation<Void> original) {
        if (delta == 0L) {
            original.call(output);
            return;
        }
        timers.fabrolia$shiftTimers(delta, true);
        try {
            original.call(output);
        } finally {
            timers.fabrolia$shiftTimers(-delta, false);
        }
    }

    /**
     * Loaded values are in W, the clock saves use. In a live level ({@code live}, else null) the entity or block
     * entity is loaded again in place ({@code /data merge}, {@code modify}, {@code remove}: a read and a write in
     * one command, under the command's claim, so at one reading of both clocks). Its timers go back to their clock
     * at once, with the readings the read used, so that writing back what was read is the identity. Leaving
     * them in W until the next tick would convert them with a later W reading:
     * up to one tick per merge whenever the island ticks before Main does (a
     * datapack merging every tick would freeze the timer).
     *
     * <p>A load does not touch the timers that are never saved: the throttles of goals and paths, the end of a
     * running behaviour. They go to W ahead of it and come back with the others. Before, they came back without
     * having left: every {@code /data} command moved them by the gap, and a datapack that edits a mob every tick
     * let its behaviours end early.
     */
    public static void load(Stamped s, ServerLevel live, ValueInput input, Operation<Void> original) {
        load(s, live == null ? null : s.fabrolia$timerBasis(), live == null ? 0L : IslandClock.wallTime(live),
                input, original);
    }

    /** {@link #load(Stamped, ServerLevel, ValueInput, Operation)} for the clock to go back to and the raw wall counter. */
    static void load(Stamped s, IslandRegistry.PIsland previous, long wall, ValueInput input,
                     Operation<Void> original) {
        if (previous != null) moveTo(s, null, wall);
        original.call(input);
        s.fabrolia$setTimerBasis(null);
        if (previous != null) moveTo(s, previous, wall);
    }

    // ------------------------------------------------------------ rules

    /** A timer moved by {@code d}: sentinels ({@code v <= floor}) stay; with
     *  {@code clamp} a result at or below the floor stops at {@code floor + 1}. */
    public static long shift(long v, long d, long floor, boolean clamp) {
        if (v <= floor) return v;
        long r = v + d;
        return clamp && r <= floor ? floor + 1 : r;
    }

    /** Camel pose tick: the sign says "sitting", 0 is the default. */
    public static long shiftSigned(long v, long d, boolean clamp) {
        if (v == 0L) return 0L;
        if (v > 0L) return shift(v, d, 0L, clamp);
        return -shift(-v, d, 0L, clamp);
    }

    /** A start stamp further ahead than any legal one is cross-clock residue. */
    public static boolean isFutureResidue(long stamp, long now, long maxLead) {
        return stamp - now > maxLead;
    }

    /**
     * A lambda-held "next start" throttle ({@code start}, read as {@code stamp})
     * that is residue of a clock that was ahead becomes due: one tick before
     * {@code now}, so both {@code now > next} and {@code now <= next} checks
     * start the behaviour. Returns the value the vanilla read sees.
     */
    public static long healFutureStart(org.apache.commons.lang3.mutable.MutableLong start, long stamp,
                                       long now, long maxLead) {
        if (!isFutureResidue(stamp, now, maxLead)) return stamp;
        long due = now - 1L;
        start.setValue(due);
        return due;
    }

    /** When a parrot sat down: vanilla knows no time after {@code now}, and lets it leave after 20 ticks. */
    public static long shoulderStart(long satDown, long now) {
        return isFutureResidue(satDown, now, 0L) ? now - 21L : satDown;
    }

    // ------------------------------------------------------------ stores

    /** All timers of {@code e}. */
    public static void shiftEntity(Entity e, long d, boolean clamp) {
        if (e instanceof ServerPlayer player) {
            ServerPlayerTimerAccessor a = (ServerPlayerTimerAccessor) player;
            a.fabrolia$setTimeEntitySatOnShoulder(shift(a.fabrolia$timeEntitySatOnShoulder(), d, 0L, clamp));
        }
        if (e instanceof LivingEntity le) {
            LivingEntityTimerAccessor a = (LivingEntityTimerAccessor) (Object) le;
            if (a.fabrolia$lastDamageSource() != null) {
                a.fabrolia$setLastDamageStamp(shift(a.fabrolia$lastDamageStamp(), d, NO_SENTINEL, clamp));
            }
            // Kinetic weapons (mobs carry spears too): feedback throttle and
            // the per-target re-hit window.
            a.fabrolia$setLastKineticHitFeedbackTime(
                    shift(a.fabrolia$lastKineticHitFeedbackTime(), d, KINETIC_FEEDBACK_UNSET, clamp));
            Object2LongMap<Entity> stabbed = a.fabrolia$recentKineticEnemies();
            if (stabbed != null) {
                for (Object2LongMap.Entry<Entity> entry : stabbed.object2LongEntrySet()) {
                    entry.setValue(shift(entry.getLongValue(), d, NO_SENTINEL, clamp));
                }
            }
            shiftBrain(le.getBrain(), d, clamp);
        }
        if (e instanceof Mob mob) {
            shiftMob(mob, d, clamp);
        }
        if (e instanceof NeutralMob m) {
            m.setPersistentAngerEndTime(shift(m.getPersistentAngerEndTime(), d, 0L, clamp));
        }
        if (e instanceof Villager v) {
            VillagerTimerAccessor a = (VillagerTimerAccessor) (Object) v;
            a.fabrolia$setLastRestockGameTime(shift(a.fabrolia$lastRestockGameTime(), d, 0L, clamp));
            a.fabrolia$setLastGossipDecayTime(shift(a.fabrolia$lastGossipDecayTime(), d, 0L, clamp));
            a.fabrolia$setLastGossipTime(shift(a.fabrolia$lastGossipTime(), d, 0L, clamp));
        }
        if (e instanceof Camel c) {
            long pose = c.getEntityData().get(Camel.LAST_POSE_CHANGE_TICK);
            long moved = shiftSigned(pose, d, clamp);
            if (moved != pose) c.getEntityData().set(Camel.LAST_POSE_CHANGE_TICK, moved);
        }
        if (e instanceof net.minecraft.world.entity.decoration.ArmorStand stand) {
            com.axalotl.fabrolia.common.mixin.timer.ArmorStandTimerAccessor a =
                    (com.axalotl.fabrolia.common.mixin.timer.ArmorStandTimerAccessor) (Object) stand;
            a.fabrolia$setLastHit(shift(a.fabrolia$lastHit(), d, 0L, clamp));
        }
        if (e instanceof CopperGolem g) {
            CopperGolemTimerAccessor a = (CopperGolemTimerAccessor) (Object) g;
            a.fabrolia$setNextWeatheringTick(shift(a.fabrolia$nextWeatheringTick(), d, 0L, clamp));
        }
    }

    /**
     * Goal and navigation throttles of a mob. They are never saved, so only a
     * clock change moves them (K2, night campaign 2026-11-18: a husk moved into
     * an island 470 ticks behind kept its MeleeAttackGoal check stamped in the
     * old clock and stood next to its target for 477-480 ticks; vanilla 28).
     * Every field is a plain "compare with now" stamp: moved without a sentinel,
     * "now - stamp" stays exactly what vanilla reads.
     */
    private static void shiftMob(Mob mob, long d, boolean clamp) {
        MobTimerAccessor m = (MobTimerAccessor) mob;
        PathNavigation nav = m.fabrolia$ownNavigation();
        if (nav != null) {
            PathNavigationTimerAccessor n = (PathNavigationTimerAccessor) nav;
            n.fabrolia$setTimeLastRecompute(shift(n.fabrolia$timeLastRecompute(), d, NO_SENTINEL, clamp));
            n.fabrolia$setLastTimeoutCheck(shift(n.fabrolia$lastTimeoutCheck(), d, NO_SENTINEL, clamp));
        }
        shiftGoals(m.fabrolia$goalSelector(), d, clamp);
        shiftGoals(m.fabrolia$targetSelector(), d, clamp);
    }

    private static void shiftGoals(GoalSelector selector, long d, boolean clamp) {
        for (WrappedGoal wrapped : selector.getAvailableGoals()) {
            Object goal = wrapped.getGoal();
            if (goal instanceof MeleeAttackGoalTimerAccessor g) {
                g.fabrolia$setLastCanUseCheck(shift(g.fabrolia$lastCanUseCheck(), d, NO_SENTINEL, clamp));
            } else if (goal instanceof PatrolGoalTimerAccessor g) {
                g.fabrolia$setCooldownUntil(shift(g.fabrolia$cooldownUntil(), d, NO_SENTINEL, clamp));
            } else if (goal instanceof BeeValidateFlowerGoalTimerAccessor g) {
                g.fabrolia$setLastValidateTick(shift(g.fabrolia$lastValidateTick(), d, NO_SENTINEL, clamp));
            } else if (goal instanceof BeeValidateHiveGoalTimerAccessor g) {
                g.fabrolia$setLastValidateTick(shift(g.fabrolia$lastValidateTick(), d, NO_SENTINEL, clamp));
            } else if (goal instanceof BeePollinateGoalTimerAccessor g) {
                for (Long2LongMap.Entry entry : g.fabrolia$unreachableFlowerCache().long2LongEntrySet()) {
                    entry.setValue(shift(entry.getLongValue(), d, NO_SENTINEL, clamp));
                }
            }
        }
    }

    private static void shiftBrain(Brain<?> brain, long d, boolean clamp) {
        BrainTimerAccessor a = (BrainTimerAccessor) (Object) brain;
        // The schedule check runs when more than 20 ticks passed; -9999 = never.
        a.fabrolia$setLastScheduleUpdate(shift(a.fabrolia$lastScheduleUpdate(), d, BRAIN_SCHEDULE_UNSET, clamp));
        Map<MemoryModuleType<?>, MemorySlot<?>> memories = a.fabrolia$memories();
        for (MemoryModuleType<Long> type : TimeMemories.ALL) {
            @SuppressWarnings("unchecked")
            MemorySlot<Long> slot = (MemorySlot<Long>) memories.get(type);
            if (slot != null && slot.hasValue()) {
                slot.set(shift(slot.value(), d, NO_SENTINEL, clamp), slot.timeToLive());
            }
        }
        for (Map<?, ? extends Set<? extends BehaviorControl<?>>> byActivity
                : a.fabrolia$availableBehaviorsByPriority().values()) {
            for (Set<? extends BehaviorControl<?>> behaviors : byActivity.values()) {
                for (BehaviorControl<?> behavior : behaviors) {
                    shiftBehavior(behavior, d, clamp);
                }
            }
        }
        for (Sensor<?> sensor : a.fabrolia$sensors().values()) {
            if (sensor instanceof NearestBedSensor bed) {
                NearestBedSensorTimerAccessor b = (NearestBedSensorTimerAccessor) (Object) bed;
                b.fabrolia$setLastUpdate(shift(b.fabrolia$lastUpdate(), d, 0L, clamp));
                for (Long2LongMap.Entry entry : b.fabrolia$batchCache().long2LongEntrySet()) {
                    entry.setValue(shift(entry.getLongValue(), d, NO_SENTINEL, clamp));
                }
            }
        }
    }

    private static void shiftBehavior(BehaviorControl<?> behavior, long d, boolean clamp) {
        if (behavior instanceof Behavior<?> b) {
            BehaviorTimerAccessor a = (BehaviorTimerAccessor) (Object) b;
            a.fabrolia$setEndTimestamp(shift(a.fabrolia$endTimestamp(), d, NO_SENTINEL, clamp));
        }
        if (behavior instanceof WorkAtPoi w) {
            WorkAtPoiTimerAccessor a = (WorkAtPoiTimerAccessor) (Object) w;
            a.fabrolia$setLastCheck(shift(a.fabrolia$lastCheck(), d, 0L, clamp));
        }
        // Behaviour fields stamped from the brain's timestamp; plain "compare
        // with now" stamps, moved without a sentinel.
        Object o = behavior;
        if (o instanceof HarvestFarmlandTimerAccessor a) {
            a.fabrolia$setNextOkStartTime(shift(a.fabrolia$nextOkStartTime(), d, NO_SENTINEL, clamp));
        } else if (o instanceof SleepInBedTimerAccessor a) {
            a.fabrolia$setNextOkStartTime(shift(a.fabrolia$nextOkStartTime(), d, NO_SENTINEL, clamp));
        } else if (o instanceof GiveGiftToHeroTimerAccessor a) {
            a.fabrolia$setTimeSinceStart(shift(a.fabrolia$timeSinceStart(), d, NO_SENTINEL, clamp));
        } else if (o instanceof VillagerMakeLoveTimerAccessor a) {
            a.fabrolia$setBirthTimestamp(shift(a.fabrolia$birthTimestamp(), d, NO_SENTINEL, clamp));
        } else if (o instanceof AnimalMakeLoveTimerAccessor a) {
            a.fabrolia$setSpawnChildAtTime(shift(a.fabrolia$spawnChildAtTime(), d, NO_SENTINEL, clamp));
        } else if (o instanceof UseBonemealTimerAccessor a) {
            a.fabrolia$setNextWorkCycleTime(shift(a.fabrolia$nextWorkCycleTime(), d, NO_SENTINEL, clamp));
        } else if (o instanceof LongJumpToRandomPosTimerAccessor a) {
            a.fabrolia$setPrepareJumpStart(shift(a.fabrolia$prepareJumpStart(), d, NO_SENTINEL, clamp));
        } else if (o instanceof PrepareRamNearestTargetTimerAccessor a) {
            Optional<Long> reached = a.fabrolia$reachedRamPositionTimestamp();
            if (reached.isPresent()) {
                a.fabrolia$setReachedRamPositionTimestamp(
                        Optional.of(shift(reached.get(), d, NO_SENTINEL, clamp)));
            }
        } else if (o instanceof DoNothingTimerAccessor a) {
            a.fabrolia$setEndTimestamp(shift(a.fabrolia$endTimestamp(), d, NO_SENTINEL, clamp));
        }
        if (behavior instanceof GateBehavior<?> g) {
            for (BehaviorControl<?> inner : ((GateBehaviorTimerAccessor) (Object) g).fabrolia$behaviors()) {
                shiftBehavior(inner, d, clamp);
            }
        }
    }

    /** Trial spawner state: cooldown end and next spawn (0 = unset). */
    public static void shiftTrialSpawner(TrialSpawner spawner, long d, boolean clamp) {
        TrialSpawnerStateDataTimerAccessor a = (TrialSpawnerStateDataTimerAccessor) (Object) spawner.getStateData();
        a.fabrolia$setCooldownEndsAt(shift(a.fabrolia$cooldownEndsAt(), d, 0L, clamp));
        a.fabrolia$setNextMobSpawnsAt(shift(a.fabrolia$nextMobSpawnsAt(), d, 0L, clamp));
    }

    // ------------------------------------------------------------ region rebase

    /**
     * Region {@code r} moves to {@code d} (Main, both domains quiescent, beside
     * the scheduled-tick rebase): every stamped entity and trial spawner in its
     * chunks moves from its own basis to {@code d}'s clock. A hopper has not ticked
     * yet in the first pass of the new owner, whatever its old clock said.
     */
    static int rebaseRegion(Region r, EpochDomain d) {
        ServerLevel level = r.level;
        if (r.fullChunks.isEmpty()
                || !((Object) level instanceof com.axalotl.fabrolia.common.mixin.world.ServerLevelEntityManagerAccessor ema)) {
            return 0;
        }
        IslandRegistry.PIsland target = d.owner;
        boolean newOwner = (r.domain == null ? null : r.domain.owner) != target;
        long wall = IslandClock.wallTime(level);
        var em = ema.fabrolia$entityManager();
        var storage = ((com.axalotl.fabrolia.common.parallelised.utils.TickingChunksAccess) em)
                .fabrolia$sectionStorage();
        int[] moved = new int[1];
        it.unimi.dsi.fastutil.longs.LongIterator it = r.fullChunks.iterator();
        while (it.hasNext()) {
            long chunkKey = it.nextLong();
            for (var section : storage.getExistingSectionsInChunk(chunkKey).toList()) {
                section.getEntities().forEach(ea -> {
                    if (ea instanceof Entity e && (Object) e instanceof Stamped s
                            && s.fabrolia$timerBasis() != target) {
                        moveTo(s, target, wall, true);
                        moved[0]++;
                    }
                });
            }
            var chunk = level.getChunkSource().getChunkNow(
                    net.minecraft.world.level.ChunkPos.getX(chunkKey),
                    net.minecraft.world.level.ChunkPos.getZ(chunkKey));
            if (chunk == null) continue;
            for (var be : chunk.getBlockEntities().values()) {
                if (newOwner && (Object) be
                        instanceof com.axalotl.fabrolia.common.mixin.timer.HopperTickTimeAccessor hopper) {
                    hopper.fabrolia$setTickedGameTime(LithiumBlockEntityTickTime.NONE);
                    LithiumBlockEntityTickTime.clearHopperVisit(be);
                }
                if (be instanceof net.minecraft.world.level.block.entity.TrialSpawnerBlockEntity t
                        && (Object) t.getTrialSpawner() instanceof Stamped s
                        && s.fabrolia$timerBasis() != target) {
                    moveTo(s, target, wall, true);
                    moved[0]++;
                }
            }
        }
        return moved[0];
    }
}
