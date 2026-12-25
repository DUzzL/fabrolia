package com.axalotl.fabrolia.common.utils;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.behavior.Behavior;
import net.minecraft.world.entity.ai.behavior.BehaviorControl;
import net.minecraft.world.entity.ai.behavior.GateBehavior;
import net.minecraft.world.entity.ai.behavior.OneShot;
import net.minecraft.world.entity.schedule.Activity;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A brain's behaviors in vanilla's walk order, in one array. Entry {@code i} is the
 * (priority, activity) pair of {@code activities[i]}; its behaviors end before {@code ends[i]}
 * and start where the previous entry ends. The arrays are never written after construction.
 *
 * <p>Behavior, OneShot and GateBehavior are called through their own class: a brain holds dozens
 * of behavior classes, so a call through BehaviorControl never inlines. An override in a
 * subclass still wins.
 */
public record FlatBehaviors(Activity[] activities, int[] ends, BehaviorControl<?>[] behaviors) {

    /**
     * The entries whose activity was in {@code active} at {@code version}. Valid until the set
     * changes, so a walk over it has to compare the version after each entry.
     */
    public record Plan(FlatBehaviors flat, SmallMembershipSet<Activity> active, int version, int[] entries) {
        public boolean matches(FlatBehaviors flat, SmallMembershipSet<Activity> active) {
            return this.flat == flat && this.active == active && this.version == active.version();
        }
    }

    public static <E extends LivingEntity> FlatBehaviors of(
            Map<Integer, Map<Activity, Set<BehaviorControl<? super E>>>> byPriority) {
        int entries = 0;
        for (var byActivity : byPriority.values()) entries += byActivity.size();
        Activity[] activities = new Activity[entries];
        int[] ends = new int[entries];
        List<BehaviorControl<?>> behaviors = new ArrayList<>();
        int i = 0;
        for (var byActivity : byPriority.values()) {
            for (var entry : byActivity.entrySet()) {
                behaviors.addAll(entry.getValue());
                activities[i] = entry.getKey();
                ends[i++] = behaviors.size();
            }
        }
        return new FlatBehaviors(activities, ends, behaviors.toArray(new BehaviorControl<?>[0]));
    }

    public Plan plan(SmallMembershipSet<Activity> active) {
        int[] found = new int[activities.length];
        int count = 0;
        for (int i = 0; i < activities.length; i++) {
            if (active.contains(activities[i])) found[count++] = i;
        }
        return new Plan(this, active, active.version(), Arrays.copyOf(found, count));
    }

    /** Tries to start each behavior of {@code entry} that is STOPPED when the walk reaches it. */
    @SuppressWarnings("unchecked")
    public <E extends LivingEntity> void startStopped(int entry, ServerLevel level, E body, long time) {
        for (int i = entry == 0 ? 0 : ends[entry - 1], end = ends[entry]; i < end; i++) {
            BehaviorControl<?> behavior = behaviors[i];
            if (behavior instanceof OneShot<?> oneShot) {
                if (oneShot.getStatus() == Behavior.Status.STOPPED && !MemoryGate.rejects(oneShot, body)) {
                    ((OneShot<E>) oneShot).tryStart(level, body, time);
                }
            } else if (behavior instanceof Behavior<?> timed) {
                if (timed.getStatus() == Behavior.Status.STOPPED) ((Behavior<E>) timed).tryStart(level, body, time);
            } else if (behavior instanceof GateBehavior<?> gate) {
                if (gate.getStatus() == Behavior.Status.STOPPED) ((GateBehavior<E>) gate).tryStart(level, body, time);
            } else if (behavior.getStatus() == Behavior.Status.STOPPED) {
                ((BehaviorControl<E>) behavior).tryStart(level, body, time);
            }
        }
    }

    /** {@code behavior.tryStart}, for the caller that just read it STOPPED. */
    @SuppressWarnings("unchecked")
    public static <E extends LivingEntity> boolean tryStart(BehaviorControl<? super E> behavior,
                                                            ServerLevel level, E body, long time) {
        if (behavior instanceof OneShot<?> oneShot) {
            return !MemoryGate.rejects(oneShot, body) && ((OneShot<E>) oneShot).tryStart(level, body, time);
        }
        return behavior.tryStart(level, body, time);
    }

    /** {@code behavior.getStatus()}. */
    public static Behavior.Status status(BehaviorControl<?> behavior) {
        if (behavior instanceof OneShot<?> oneShot) return oneShot.getStatus();
        if (behavior instanceof Behavior<?> timed) return timed.getStatus();
        if (behavior instanceof GateBehavior<?> gate) return gate.getStatus();
        return behavior.getStatus();
    }
}
