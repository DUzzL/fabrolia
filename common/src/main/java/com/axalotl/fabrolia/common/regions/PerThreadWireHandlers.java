package com.axalotl.fabrolia.common.regions;

import com.google.common.collect.MapMaker;

import java.util.concurrent.ConcurrentMap;
import java.util.function.Supplier;

/**
 * One wire handler per executing thread for one level (Alternate Current's
 * {@code WireHandler}; generic so that this class never links it).
 *
 * <p>Owned by the level's own handler and reachable only through it. A handler
 * references its level, so a {@code ThreadLocal} value would keep an unloaded level
 * alive on every worker; here level, map and handlers are one cycle that is collected
 * together, without an unload hook. The keys are weak: a retired worker's handler goes
 * with its thread.
 */
public final class PerThreadWireHandlers<H> {

    private final ConcurrentMap<Thread, H> handlers = new MapMaker().weakKeys().makeMap();
    private final Supplier<H> factory;

    /** {@code own}, the level's handler, stays the handler of the constructing thread (Main). */
    public PerThreadWireHandlers(H own, Supplier<H> factory) {
        this.factory = factory;
        this.handlers.put(Thread.currentThread(), own);
    }

    /** The calling thread's handler; a nested call on that thread gets the same one. */
    public H current() {
        Thread thread = Thread.currentThread();
        H handler = handlers.get(thread);
        if (handler == null) {
            // Only this thread ever writes its own key.
            handler = factory.get();
            handlers.put(thread, handler);
        }
        return handler;
    }
}
