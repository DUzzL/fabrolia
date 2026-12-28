package com.axalotl.fabrolia.common.utils;

import net.minecraft.world.entity.ai.behavior.Behavior;
import net.minecraft.world.entity.ai.behavior.BehaviorControl;
import net.minecraft.world.entity.ai.behavior.GateBehavior;
import net.minecraft.world.entity.ai.behavior.OneShot;
import org.spongepowered.asm.mixin.transformer.ClassInfo;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;

public final class RunningBehaviorMarks {
    private RunningBehaviorMarks() {}

    public interface Source {
        void fabrolia$bindRunningMark(Slot slot);
        void fabrolia$unbindRunningMark(int[] marks);
    }

    private static final VarHandle MARKS = MethodHandles.arrayElementVarHandle(int[].class);
    private static final int ALWAYS = -1;
    public static final Slot SHARED = new Slot(null, 0);

    // Controls retain their own mark, not a brain or a snapshot of its other controls.
    public record Slot(int[] marks, int index) {
        public void started() {
            int state;
            do {
                state = state(marks, index);
                if (state == ALWAYS) return;
                // A racing RUNNING transition must not be cleared by an older STOPPED check.
                int next = (state + 2) | 1;
                if (MARKS.compareAndSet(marks, index, state, next < 0 ? ALWAYS : next)) return;
            } while (true);
        }

        public void alwaysAsk() {
            MARKS.setVolatile(marks, index, ALWAYS);
        }
    }

    private static final ClassValue<Boolean> NATIVE_STATUS = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            if (!type.getName().startsWith("net.minecraft.")) return false;
            Class<?> owner;
            try {
                owner = type.getMethod("getStatus").getDeclaringClass();
            } catch (NoSuchMethodException e) {
                throw new AssertionError(e);
            }
            if (owner != Behavior.class && owner != OneShot.class && owner != GateBehavior.class) return false;
            for (var mixin : ClassInfo.forName(owner.getName()).getAppliedMixins()) {
                String name = mixin.getClassName();
                if (!name.startsWith("com.axalotl.fabrolia.")
                        && !name.equals("net.caffeinemc.mods.lithium.mixin.ai.task.memory_changes.BehaviorMixin")
                        && !name.equals("net.caffeinemc.mods.lithium.mixin.ai.task.replace_streams.GateBehaviorMixin")) {
                    return false;
                }
            }
            return true;
        }
    };

    public static int[] bind(BehaviorControl<?>[] behaviors) {
        int[] marks = new int[behaviors.length];
        for (int i = 0; i < behaviors.length; i++) {
            BehaviorControl<?> behavior = behaviors[i];
            if (behavior instanceof Source source && NATIVE_STATUS.get(behavior.getClass())) {
                marks[i] = 1; // Ask once even if the control started before this snapshot.
                source.fabrolia$bindRunningMark(new Slot(marks, i));
            } else {
                marks[i] = ALWAYS;
            }
        }
        return marks;
    }

    public static void unbind(BehaviorControl<?>[] behaviors, int[] marks) {
        for (int i = 0; i < behaviors.length; i++) {
            MARKS.setVolatile(marks, i, ALWAYS);
            if (behaviors[i] instanceof Source source) source.fabrolia$unbindRunningMark(marks);
        }
    }

    public static int state(int[] marks, int index) {
        return (int) MARKS.getAcquire(marks, index);
    }

    public static void observedStopped(int[] marks, int index, int state) {
        if (state != ALWAYS) MARKS.compareAndSet(marks, index, state, state & ~1);
    }
}
