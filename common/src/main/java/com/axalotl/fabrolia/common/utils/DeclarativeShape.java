package com.axalotl.fabrolia.common.utils;

import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.MemoryStatus;

import java.util.ArrayList;
import java.util.List;

/**
 * What one BehaviorBuilder node does before its first observable step: the memory conditions it
 * reads, in evaluation order. Recorded while the builder composes its nodes.
 *
 * <p>A memory read, a constant and DataFixerUpper's own currying functions have no effect. Anything
 * else (a behavior's own function, {@code ifTriggered}, a node nothing recorded) does, so no
 * condition after it counts. A failing condition of the recorded prefix therefore makes the whole
 * trigger answer {@code false} with nothing having happened.
 */
public final class DeclarativeShape {

    /** Implemented on BehaviorBuilder by its shape mixin. */
    public interface Shaped {
        DeclarativeShape fabrolia$shape();

        void fabrolia$shape(DeclarativeShape shape);
    }

    public static final DeclarativeShape OPAQUE = new DeclarativeShape(List.of(), false, null);

    private record Condition(MemoryModuleType<?> type, MemoryStatus status) {}

    private final List<Condition> prefix;
    /** The whole node is free of effects, so the conditions of the next one still count. */
    private final boolean pure;
    /** The value of a constant node: the only functions that can be inspected before they run. */
    private final Object constant;

    private DeclarativeShape(List<Condition> prefix, boolean pure, Object constant) {
        this.prefix = prefix;
        this.pure = pure;
        this.constant = constant;
    }

    /** The shape of a builder box, {@link #OPAQUE} when nothing was recorded for it. */
    public static DeclarativeShape of(Object box) {
        DeclarativeShape shape = box instanceof Shaped shaped ? shaped.fabrolia$shape() : null;
        return shape == null ? OPAQUE : shape;
    }

    /** {@code registered}, {@code present} or {@code absent}. */
    public static DeclarativeShape condition(MemoryModuleType<?> type, MemoryStatus status) {
        return new DeclarativeShape(List.of(new Condition(type, status)), true, null);
    }

    /** {@code point}: a null constant fails on its own, which no memory condition describes. */
    public static DeclarativeShape constant(Object value) {
        return value == null ? OPAQUE : new DeclarativeShape(List.of(), true, value);
    }

    public static DeclarativeShape map(Object function, DeclarativeShape child) {
        return new DeclarativeShape(child.prefix, child.pure && isLibrary(function), null);
    }

    /**
     * {@code ap}: the arguments are evaluated in order, then the function node, then the function
     * is applied to the arguments.
     */
    public static DeclarativeShape apply(DeclarativeShape function, DeclarativeShape... arguments) {
        List<Condition> conditions = new ArrayList<>();
        for (DeclarativeShape argument : arguments) {
            conditions.addAll(argument.prefix);
            if (!argument.pure) return new DeclarativeShape(List.copyOf(conditions), false, null);
        }
        conditions.addAll(function.prefix);
        return new DeclarativeShape(List.copyOf(conditions),
                function.pure && isLibrary(function.constant), null);
    }

    /** The conditions that can reject the trigger early, or {@code null} when there are none. */
    public MemoryGate gate() {
        int size = prefix.size();
        if (size == 0) return null;
        MemoryModuleType<?>[] types = new MemoryModuleType<?>[size];
        MemoryStatus[] statuses = new MemoryStatus[size];
        for (int i = 0; i < size; i++) {
            types[i] = prefix.get(i).type();
            statuses[i] = prefix.get(i).status();
        }
        return new MemoryGate(types, statuses);
    }

    /** Applicative's default {@code ap5} and up curry with these before the behavior's function runs. */
    private static boolean isLibrary(Object function) {
        return function != null && function.getClass().getName().startsWith("com.mojang.datafixers.");
    }
}
