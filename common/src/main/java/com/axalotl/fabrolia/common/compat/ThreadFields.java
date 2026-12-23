package com.axalotl.fabrolia.common.compat;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Constructor;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Per-thread values of fields another mod uses to hand something from one step of a call
 * to a later step of the same call. {@link ModSharedState} redirects the field accesses
 * here: with islands on several threads, a second call would otherwise overwrite or
 * consume the value of the first.
 *
 * <p>The owners are game singletons with identity equality (a block, a level's entity
 * manager). They are held weakly: a call that ends without clearing its value must not
 * keep an unloaded level.
 */
public final class ThreadFields {

    private static final Logger LOGGER = LoggerFactory.getLogger("Fabrolia");

    private static final Map<String, ThreadLocal<Map<Object, Object>>> FIELDS = new ConcurrentHashMap<>();
    private static final ThreadLocal<Set<String>> FLAGS = ThreadLocal.withInitial(HashSet::new);
    private static final Map<String, ThreadLocal<ArrayDeque<Object>>> DEQUES = new ConcurrentHashMap<>();
    private static final Map<String, ThreadLocal<WeakHashMap<Object, Object>>> WEAK_MAPS = new ConcurrentHashMap<>();
    private static final ThreadLocal<Map<Object, Object>> COPIES = ThreadLocal.withInitial(WeakHashMap::new);

    private ThreadFields() {
    }

    /** Reads {@code field} of {@code owner} for this thread; {@code null} if it was not set. */
    public static Object get(Object owner, String field) {
        return values(field).get(owner);
    }

    /** Sets {@code field} of {@code owner} for this thread. */
    public static void set(Object owner, Object value, String field) {
        if (value == null) {
            values(field).remove(owner);
        } else {
            values(field).put(owner, value);
        }
    }

    /** Reads the number {@code field} of {@code owner} for this thread; 0 if it was not set. */
    public static long getLong(Object owner, String field) {
        return get(owner, field) instanceof Long value ? value : 0L;
    }

    /** Sets the number {@code field} of {@code owner} for this thread. */
    public static void setLong(Object owner, long value, String field) {
        set(owner, value, field);
    }

    /** Reads the static flag {@code flag} for this thread; {@code false} if it was not set. */
    public static boolean getFlag(String flag) {
        return FLAGS.get().contains(flag);
    }

    /** Sets the static flag {@code flag} for this thread. */
    public static void setFlag(boolean value, String flag) {
        if (value) {
            FLAGS.get().add(flag);
        } else {
            FLAGS.get().remove(flag);
        }
    }

    /** This thread's deque in place of the static {@code field}. */
    public static ArrayDeque<?> deque(String field) {
        return DEQUES.computeIfAbsent(field, name -> ThreadLocal.withInitial(ArrayDeque::new)).get();
    }

    /** This thread's weak map in place of the static {@code field}. */
    public static WeakHashMap<?, ?> weakMap(String field) {
        return WEAK_MAPS.computeIfAbsent(field, name -> ThreadLocal.withInitial(WeakHashMap::new)).get();
    }

    /**
     * This thread's object of the class of {@code shared}, which {@code owner} has in a field and which holds the
     * data of a running call.
     */
    public static Object copy(Object owner, Object shared) {
        return shared == null ? null : COPIES.get().computeIfAbsent(shared, field -> newCopy(owner, field));
    }

    private static Object newCopy(Object owner, Object shared) {
        try {
            for (Constructor<?> constructor : shared.getClass().getConstructors()) {
                if (constructor.getParameterCount() == 1 && constructor.getParameterTypes()[0].isInstance(owner)) {
                    return constructor.newInstance(owner);
                }
            }
        } catch (ReflectiveOperationException failed) {
            LOGGER.debug("No own {} for a thread", shared.getClass().getName(), failed);
        }
        LOGGER.warn("Fabrolia does not know this version of {}: regions share one object of it",
                shared.getClass().getName());
        return shared;
    }

    private static Map<Object, Object> values(String field) {
        return FIELDS.computeIfAbsent(field, name -> ThreadLocal.withInitial(WeakHashMap::new)).get();
    }
}
