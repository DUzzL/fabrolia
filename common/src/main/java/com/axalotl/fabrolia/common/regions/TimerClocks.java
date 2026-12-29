package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.mixin.timer.AnimalMakeLoveTimerAccessor;
import com.axalotl.fabrolia.common.mixin.timer.ArmorStandTimerAccessor;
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
import com.axalotl.fabrolia.common.mixin.timer.HopperTickTimeAccessor;
import com.axalotl.fabrolia.common.mixin.timer.LivingEntityTimerAccessor;
import com.axalotl.fabrolia.common.mixin.timer.LongJumpToRandomPosTimerAccessor;
import com.axalotl.fabrolia.common.mixin.timer.MeleeAttackGoalTimerAccessor;
import com.axalotl.fabrolia.common.mixin.timer.MobTimerAccessor;
import com.axalotl.fabrolia.common.mixin.timer.NearestBedSensorTimerAccessor;
import com.axalotl.fabrolia.common.mixin.timer.PathNavigationTimerAccessor;
import com.axalotl.fabrolia.common.mixin.timer.PatrolGoalTimerAccessor;
import com.axalotl.fabrolia.common.mixin.timer.PistonLastTickedAccessor;
import com.axalotl.fabrolia.common.mixin.timer.PrepareRamNearestTargetTimerAccessor;
import com.axalotl.fabrolia.common.mixin.timer.ServerPlayerTimerAccessor;
import com.axalotl.fabrolia.common.mixin.timer.SleepInBedTimerAccessor;
import com.axalotl.fabrolia.common.mixin.timer.TrialSpawnerStateDataTimerAccessor;
import com.axalotl.fabrolia.common.mixin.timer.UseBonemealTimerAccessor;
import com.axalotl.fabrolia.common.mixin.timer.VillagerMakeLoveTimerAccessor;
import com.axalotl.fabrolia.common.mixin.timer.VillagerTimerAccessor;
import com.axalotl.fabrolia.common.mixin.timer.WorkAtPoiTimerAccessor;
import com.axalotl.fabrolia.common.mixin.world.ServerLevelEntityManagerAccessor;
import com.axalotl.fabrolia.common.parallelised.utils.TickingChunksAccess;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import it.unimi.dsi.fastutil.longs.Long2LongMap;
import it.unimi.dsi.fastutil.longs.LongIterator;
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
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.entity.TrialSpawnerBlockEntity;
import net.minecraft.world.level.block.entity.trialspawner.TrialSpawner;
import net.minecraft.world.level.block.piston.PistonMovingBlockEntity;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;
import org.apache.commons.lang3.mutable.MutableLong;

/**
 * Clock-domain ownership and rebasing of absolute game-time timers on entities and stamped block entities
 * (sibling of {@link TickDomains}).
 *
 * <p>Each {@link Stamped} tracks the clock basis its timers are expressed in (an island, or null for wall
 * time W). Saves shift into W and back; loads start in W (and immediately return to the live basis on
 * in-place reloads); region moves rebase alongside scheduled ticks ({@link #rebaseRegion}); ticks reconcile
 * any mismatch via {@link #ensureCurrent}. Shifts preserve {@code stamp - now} while keeping sentinels intact.
 * Deliberate deviations: old saves load island-clock values as W once; /data timers differ from gametime by an
 * overloaded island's lag; a neighbour may read the old clock once; lambda-held throttles are only healed.
 */
public final class TimerClocks {

    /** Duck on entities and stamped block entities for timer clock basis and shifting. */
    public interface Stamped {
        IslandRegistry.PIsland fabrolia$timerBasis();

        void fabrolia$setTimerBasis(IslandRegistry.PIsland basis);

        void fabrolia$shiftTimers(long delta, boolean clamp);
    }

    /** Lazy holder: entities can be constructed before the memory registry is bootstrapped. */
    private static final class TimeMemories {
        static final List<MemoryModuleType<Long>> ALL = List.of(
                MemoryModuleType.HEARD_BELL_TIME,
                MemoryModuleType.CANT_REACH_WALK_TARGET_SINCE,
                MemoryModuleType.LAST_SLEPT,
                MemoryModuleType.LAST_WOKEN,
                MemoryModuleType.LAST_WORKED_AT_POI);
    }

    static final long BRAIN_SCHEDULE_UNSET = -9999L;
    static final long NO_SENTINEL = Long.MIN_VALUE;
    static final long KINETIC_FEEDBACK_UNSET = -1L;

    public static final long ACQUIRE_POI_MAX_LEAD = 40L;
    public static final long ACQUIRE_POI_RETRY_MAX_LEAD = 400L;
    public static final long HOME_SEARCH_MAX_LEAD = 20L;
    public static final long HOME_SEARCH_CACHE_MAX_LEAD = 60L;
    public static final long BANNER_RETRY_MAX_LEAD = 600L;
    public static final long STROLL_TO_POI_MAX_LEAD = 80L;
    public static final long STROLL_TO_POI_LIST_MAX_LEAD = 100L;
    public static final long STROLL_AROUND_POI_MAX_LEAD = 180L;

    private TimerClocks() {}

    /** Island whose clock {@link IslandClock#contextTime} reads on this thread, or null for wall time W. */
    public static IslandRegistry.PIsland currentBasis() {
        if (!(Thread.currentThread() instanceof RegionWorkerThread w)) return null;
        Region r = w.currentRegion;
        EpochDomain d = r != null ? r.domain : w.currentDomain;
        if (d == null || d.unitGameTime == 0L) return null;
        return d.owner;
    }

    static long now(IslandRegistry.PIsland basis, long wall) {
        if (basis == null) return wall;
        if (basis.retired) return basis.logicalTick + Math.max(0L, wall - basis.retiredWallTime);
        return VibrationDomains.domainNow(basis.logicalTick, basis.domain.unitGameTime);
    }

    /**
     * Shift from {@code from} to {@code to}. An island less than {@link MainClock#OVERLOAD_LAG} behind W
     * is treated as being at W to avoid +/-1 tick jitter on every transfer.
     */
    static long delta(IslandRegistry.PIsland from, IslandRegistry.PIsland to, long wall) {
        return from == to ? 0L : worldTime(to, wall) - worldTime(from, wall);
    }

    private static long worldTime(IslandRegistry.PIsland basis, long wall) {
        long now = now(basis, wall);
        long behind = wall - now;
        return behind > 0L && behind < MainClock.OVERLOAD_LAG ? wall : now;
    }

    public static void ensureCurrent(Stamped s, ServerLevel level) {
        IslandRegistry.PIsland target = currentBasis();
        IslandRegistry.PIsland basis = s.fabrolia$timerBasis();
        if (basis == target) return;
        moveTo(s, target, IslandClock.wallTime(level));
    }

    static void moveTo(Stamped s, IslandRegistry.PIsland target, long wall) {
        moveTo(s, target, wall, false);
    }

    /** {@code merged}: use exact raw-counter difference alongside a region's scheduled-tick rebase. */
    static void moveTo(Stamped s, IslandRegistry.PIsland target, long wall, boolean merged) {
        IslandRegistry.PIsland basis = s.fabrolia$timerBasis();
        long d = merged && basis != null && target != null
                ? now(target, wall) - now(basis, wall) : delta(basis, target, wall);
        if (d != 0L) s.fabrolia$shiftTimers(d, true);
        s.fabrolia$setTimerBasis(target);
    }

    /** Shift needed to express {@code s}'s timers in W for saving (may be negative if basis is ahead of W). */
    // A clamped timer is saved as floor+1 and reads back more recent than it was (but still expired).
    public static long toWallForSave(Stamped s, ServerLevel level) {
        return toWallForSave(s.fabrolia$timerBasis(), IslandClock.wallTime(level));
    }

    static long toWallForSave(IslandRegistry.PIsland basis, long wall) {
        return delta(basis, null, wall);
    }

    public static void saveInWallTime(Stamped timers, long delta, ValueOutput output, Operation<Void> original) {
        if (delta == 0L) {
            original.call(output);
            return;
        }
        VillagerTimerAccessor villager = timers instanceof VillagerTimerAccessor access ? access : null;
        boolean gossipOriginHitsZero = villager != null && villager.fabrolia$lastGossipDecayTime() == -delta;
        timers.fabrolia$shiftTimers(delta, true);
        try {
            original.call(output);
        } finally {
            timers.fabrolia$shiftTimers(-delta, false);
            // The disk sentinel cannot represent an elapsed interval starting at 0.
            if (gossipOriginHitsZero) villager.fabrolia$setLastGossipDecayTime(-delta);
        }
    }

    /**
     * Loads W-basis data; when {@code live != null} (in-place {@code /data} reload), shifts transient
     * timers to W first and moves everything back to the previous basis using the same wall reading.
     */
    public static void load(Stamped s, ServerLevel live, ValueInput input, Operation<Void> original) {
        load(s, live == null ? null : s.fabrolia$timerBasis(), live == null ? 0L : IslandClock.wallTime(live),
                input, original);
    }

    static void load(Stamped s, IslandRegistry.PIsland previous, long wall, ValueInput input,
                     Operation<Void> original) {
        if (previous != null) moveTo(s, null, wall);
        original.call(input);
        s.fabrolia$setTimerBasis(null);
        if (previous != null) moveTo(s, previous, wall);
    }

    /**
     * Shifts {@code v} by {@code d}; sentinels ({@code v <= floor}) stay fixed, and {@code clamp} stops at {@code floor
     * + 1}.
     */
    public static long shift(long v, long d, long floor, boolean clamp) {
        if (v <= floor) return v;
        long r = v + d;
        return clamp && r <= floor ? floor + 1 : r;
    }

    /** Camel pose tick: sign encodes sitting, 0 is default. */
    public static long shiftSigned(long v, long d, boolean clamp) {
        if (v == 0L) return 0L;
        if (v > 0L) return shift(v, d, 0L, clamp);
        return -shift(-v, d, 0L, clamp);
    }

    public static boolean isFutureResidue(long stamp, long now, long maxLead) {
        return stamp - now > maxLead;
    }

    /** Marks a lambda-held throttle stamp as due ({@code now - 1}) if it exceeds {@code maxLead}. */
    public static long healFutureStart(MutableLong start, long stamp, long now, long maxLead) {
        if (!isFutureResidue(stamp, now, maxLead)) return stamp;
        long due = now - 1L;
        start.setValue(due);
        return due;
    }

    /** Parrot shoulder timestamp: treat future residue as sat down > 20 ticks ago so it may leave immediately. */
    public static long shoulderStart(long satDown, long now) {
        return isFutureResidue(satDown, now, 0L) ? now - 21L : satDown;
    }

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
        if (e instanceof Mob mob) shiftMob(mob, d, clamp);
        if (e instanceof NeutralMob m) m.setPersistentAngerEndTime(shift(m.getPersistentAngerEndTime(), d, 0L, clamp));
        if (e instanceof Villager v) {
            VillagerTimerAccessor a = (VillagerTimerAccessor) (Object) v;
            a.fabrolia$setLastRestockGameTime(shift(a.fabrolia$lastRestockGameTime(), d, 0L, clamp));
            long origin = a.fabrolia$lastGossipDecayTime();
            if (origin != 0L) {
                long moved = origin + d;
                // Negative origins are valid; only 0 means the interval has not started.
                a.fabrolia$setLastGossipDecayTime(moved == 0L ? 1L : moved);
            }
            a.fabrolia$setLastGossipTime(shift(a.fabrolia$lastGossipTime(), d, 0L, clamp));
        }
        if (e instanceof Camel c) {
            long pose = c.getEntityData().get(Camel.LAST_POSE_CHANGE_TICK);
            long moved = shiftSigned(pose, d, clamp);
            if (moved != pose) c.getEntityData().set(Camel.LAST_POSE_CHANGE_TICK, moved);
        }
        if (e instanceof ArmorStand stand) {
            ArmorStandTimerAccessor a = (ArmorStandTimerAccessor) (Object) stand;
            a.fabrolia$setLastHit(shift(a.fabrolia$lastHit(), d, 0L, clamp));
        }
        if (e instanceof CopperGolem g) {
            CopperGolemTimerAccessor a = (CopperGolemTimerAccessor) (Object) g;
            a.fabrolia$setNextWeatheringTick(shift(a.fabrolia$nextWeatheringTick(), d, 0L, clamp));
        }
    }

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
                for (BehaviorControl<?> behavior : behaviors) shiftBehavior(behavior, d, clamp);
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
                a.fabrolia$setReachedRamPositionTimestamp(Optional.of(shift(reached.get(), d, NO_SENTINEL, clamp)));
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

    public static void shiftTrialSpawner(TrialSpawner spawner, long d, boolean clamp) {
        TrialSpawnerStateDataTimerAccessor a = (TrialSpawnerStateDataTimerAccessor) (Object) spawner.getStateData();
        a.fabrolia$setCooldownEndsAt(shift(a.fabrolia$cooldownEndsAt(), d, 0L, clamp));
        a.fabrolia$setNextMobSpawnsAt(shift(a.fabrolia$nextMobSpawnsAt(), d, 0L, clamp));
    }

    private static long clockOf(EpochDomain d, ServerLevel level) {
        return d != null && d.owner != null ? d.owner.logicalTick : level.getGameTime();
    }

    /**
     * Rebases every stamped entity, trial spawner, moving piston, and hopper tick-time in {@code r} onto
     * {@code d} (Main, quiescent).
     */
    static int rebaseRegion(Region r, EpochDomain d) {
        ServerLevel level = r.level;
        if (r.fullChunks.isEmpty() || !((Object) level instanceof ServerLevelEntityManagerAccessor ema)) return 0;
        IslandRegistry.PIsland target = d.owner;
        boolean newOwner = (r.domain == null ? null : r.domain.owner) != target;
        long wall = IslandClock.wallTime(level);
        long clockShift = clockOf(d, level) - clockOf(r.domain, level);
        var em = ema.fabrolia$entityManager();
        var storage = ((TickingChunksAccess) em).fabrolia$sectionStorage();
        int[] moved = new int[1];
        LongIterator it = r.fullChunks.iterator();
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
            var chunk = level.getChunkSource().getChunkNow(ChunkPos.getX(chunkKey), ChunkPos.getZ(chunkKey));
            if (chunk == null) continue;
            for (var be : chunk.getBlockEntities().values()) {
                if (newOwner && (Object) be instanceof HopperTickTimeAccessor hopper) {
                    hopper.fabrolia$setTickedGameTime(LithiumBlockEntityTickTime.NONE);
                    LithiumBlockEntityTickTime.clearHopperVisit(be);
                }
                if (newOwner && be instanceof PistonMovingBlockEntity piston) {
                    // A sticky piston drops its block when the block moved in the current tick. Main's tick has begun
                    // when a region comes to it, so nothing has moved in it yet.
                    ((PistonLastTickedAccessor) piston).fabrolia$setLastTicked(
                            target == null ? Long.MIN_VALUE : piston.getLastTicked() + clockShift);
                }
                if (be instanceof TrialSpawnerBlockEntity t && (Object) t.getTrialSpawner() instanceof Stamped s
                        && s.fabrolia$timerBasis() != target) {
                    moveTo(s, target, wall, true);
                    moved[0]++;
                }
            }
        }
        return moved[0];
    }
}
