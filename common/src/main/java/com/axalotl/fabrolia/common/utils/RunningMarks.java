package com.axalotl.fabrolia.common.utils;

import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.behavior.Behavior;
import net.minecraft.world.entity.ai.behavior.BehaviorControl;
import net.minecraft.world.entity.ai.behavior.GateBehavior;
import net.minecraft.world.entity.ai.behavior.OneShot;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;

import java.util.List;

/**
 * Which behaviors of one brain's flat snapshot may be RUNNING, so that listing the running ones
 * does not touch every stopped behavior of every activity.
 *
 * <p>Vanilla makes a behavior RUNNING only in the final {@code tryStart} of Behavior, OneShot and
 * GateBehavior, which report it here. A stop needs no report: a marked behavior's status is still
 * read, and the mark is dropped when it reads STOPPED. Everything that cannot be tracked that way
 * is read on every listing: other controls, {@code getStatus} overrides, and an instance that
 * already reports to another brain or another slot.
 */
public final class RunningMarks {

    /** Implemented on Behavior, OneShot and GateBehavior by the running mark mixin. */
    public interface Source {
        /** Reports later starts to {@code slot} of {@code marks}; false if {@code marks} may not take over. */
        boolean fabrolia$reportTo(RunningMarks marks, int slot);
    }

    private static final byte STOPPED = 0;
    private static final byte STARTED = 1;
    private static final byte UNTRACKED = 2;

    /** Whether {@code getStatus} is the one that reads the field {@code tryStart} writes. */
    private static final ClassValue<Boolean> REPORTS_ITS_STARTS = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            try {
                Class<?> declaring = type.getMethod("getStatus").getDeclaringClass();
                return declaring == Behavior.class || declaring == OneShot.class || declaring == GateBehavior.class;
            } catch (NoSuchMethodException e) {
                throw new AssertionError(e);
            }
        }
    };

    private final Object brain;
    private final BehaviorControl<?>[] behaviors;
    private final byte[] slots;

    /** @param previous the same brain's marks for an older snapshot, or null */
    public RunningMarks(BehaviorControl<?>[] behaviors, RunningMarks previous) {
        this.brain = previous == null ? new Object() : previous.brain;
        this.behaviors = behaviors;
        this.slots = new byte[behaviors.length];
        for (int i = 0; i < behaviors.length; i++) {
            BehaviorControl<?> behavior = behaviors[i];
            if (behavior instanceof Source source && REPORTS_ITS_STARTS.get(behavior.getClass())
                    && source.fabrolia$reportTo(this, i)) {
                if (FlatBehaviors.status(behavior) == Behavior.Status.RUNNING) slots[i] = STARTED;
            } else {
                slots[i] = UNTRACKED;
            }
        }
    }

    public boolean covers(BehaviorControl<?>[] snapshot) {
        return behaviors == snapshot;
    }

    /** Whether a source now reporting to {@code current} may report here instead. */
    public boolean takesOver(RunningMarks current) {
        return current == null || current != this && current.brain == brain;
    }

    public void started(int slot) {
        slots[slot] = STARTED;
    }

    /** The RUNNING behaviors in snapshot order, as vanilla's {@code getRunningBehaviors()} lists them. */
    @SuppressWarnings("unchecked")
    public <E extends LivingEntity> List<BehaviorControl<? super E>> running() {
        ObjectArrayList<BehaviorControl<? super E>> running = new ObjectArrayList<>();
        for (int i = 0; i < slots.length; i++) {
            byte slot = slots[i];
            if (slot == STOPPED) continue;
            BehaviorControl<?> behavior = behaviors[i];
            if (FlatBehaviors.status(behavior) == Behavior.Status.RUNNING) {
                running.add((BehaviorControl<? super E>) behavior);
            } else if (slot == STARTED) {
                slots[i] = STOPPED;
            }
        }
        return running;
    }
}
