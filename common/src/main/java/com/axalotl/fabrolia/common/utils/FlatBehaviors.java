package com.axalotl.fabrolia.common.utils;

import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.behavior.Behavior;
import net.minecraft.world.entity.ai.behavior.BehaviorControl;
import net.minecraft.world.entity.ai.behavior.OneShot;
import net.minecraft.world.entity.schedule.Activity;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A brain's behaviors in vanilla's walk order, in one array. Entry {@code i} is the
 * (priority, activity) pair of {@code activities[i]}; its behaviors end before {@code ends[i]}
 * and start where the previous entry ends. The arrays are never written after construction.
 */
public record FlatBehaviors(Activity[] activities, int[] ends, BehaviorControl<?>[] behaviors) {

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

    /**
     * {@code behavior.getStatus()}. A brain holds dozens of behavior classes, so the interface
     * call never inlines; nearly all of them extend one of these two, where it does. An
     * override in a Behavior subclass still wins.
     */
    public static Behavior.Status status(BehaviorControl<?> behavior) {
        if (behavior instanceof OneShot<?> oneShot) return oneShot.getStatus();
        if (behavior instanceof Behavior<?> timed) return timed.getStatus();
        return behavior.getStatus();
    }
}
