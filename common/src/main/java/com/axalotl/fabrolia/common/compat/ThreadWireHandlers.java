package com.axalotl.fabrolia.common.compat;

import java.util.Map;

/**
 * Alternate Current's wire handler, one per thread.
 *
 * <p>The mod keeps one {@code WireHandler} per level. Between two calls the handler holds
 * nothing but its configuration, but inside a call it holds the network being updated, the
 * update queues and the "already updating" flag. Two islands with redstone would work on
 * the same network at the same time. A lock is no way out: a redstone update can wait for a
 * chunk, which Main loads, while Main waits for the lock.
 *
 * <p>So {@code ServerLevel.alternate_current$getWireHandler()} answers every thread with a
 * handler of its own ({@link WireHandlerTransform}). All of them share the configuration
 * object of the level's handler, which the mod's command changes.
 */
public final class ThreadWireHandlers {

    /** Implemented by the mod's handler class ({@code AlternateCurrentWireHandlerMixin}). */
    public interface LevelHandler {

        /** The handlers made from this one, by the thread that uses them. */
        Map<Thread, Object> fabrolia$threadHandlers();

        /**
         * A new handler for the same level and configuration. {@link WireHandlerTransform}
         * writes it; a version it does not know keeps the one shared handler.
         */
        default Object fabrolia$newThreadHandler() {
            return this;
        }
    }

    private ThreadWireHandlers() {
    }

    /** The handler for this thread; called in place of returning {@code levelHandler}. */
    public static Object forCurrentThread(Object levelHandler) {
        if (levelHandler == null) {
            return null; // the level is still being constructed
        }
        LevelHandler handler = (LevelHandler) levelHandler;
        Map<Thread, Object> handlers = handler.fabrolia$threadHandlers();
        Thread thread = Thread.currentThread();
        Object own = handlers.get(thread);
        if (own == null) {
            // The level owns the map, so nothing outlives the level. Replaced workers
            // would only pile up here on a server that restarts its scheduler.
            handlers.keySet().removeIf(user -> !user.isAlive());
            own = handler.fabrolia$newThreadHandler();
            handlers.put(thread, own);
        }
        return own;
    }
}
