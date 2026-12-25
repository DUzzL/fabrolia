package com.axalotl.fabrolia.common.parallelised.advancement;

import net.minecraft.commands.Commands;

import java.lang.reflect.Field;

/**
 * Suspends {@code Commands.CURRENT_EXECUTION_CONTEXT} while running routed advancement work so a
 * drain nested inside a command (e.g. kick -> {@code PlayerList.remove}) executes immediately
 * instead of queuing after the enclosing command and player save.
 */
final class CommandContextIsolation {

    private static final ThreadLocal<Object> CURRENT_EXECUTION_CONTEXT = resolve();

    private CommandContextIsolation() {}

    static void runTopLevel(Runnable body) {
        Object enclosing = CURRENT_EXECUTION_CONTEXT.get();
        if (enclosing == null) {
            body.run();
            return;
        }
        CURRENT_EXECUTION_CONTEXT.set(null);
        try {
            body.run();
        } finally {
            CURRENT_EXECUTION_CONTEXT.set(enclosing);
        }
    }

    @SuppressWarnings("unchecked")
    private static ThreadLocal<Object> resolve() {
        try {
            Field field = Commands.class.getDeclaredField("CURRENT_EXECUTION_CONTEXT");
            field.setAccessible(true);
            return (ThreadLocal<Object>) field.get(null);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Commands.CURRENT_EXECUTION_CONTEXT is unavailable", failure);
        }
    }
}
