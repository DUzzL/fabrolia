package com.axalotl.fabrolia.common.compat;

import org.jspecify.annotations.Nullable;

import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentMap;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;

/**
 * The data mods attach to a level or to the server, which every island reads and writes. Both loaders keep it
 * in an {@link IdentityHashMap}; this one takes its place. An entry removed from that map moves others for a
 * moment, so a reader on another thread misses data that is there, and puts its default over it.
 *
 * <p>A change copies the map (it has an entry per mod that uses it), so readers and walks take no lock and see
 * the state of one moment. What the views return is that state: it is read only.
 */
public final class SharedAttachments<K, V> extends IdentityHashMap<K, V> implements ConcurrentMap<K, V> {
    private volatile IdentityHashMap<K, V> current = new IdentityHashMap<>(4);
    /** Guarded by this: first values their maker is about to store ({@link #claimFirst}). */
    private final IdentityHashMap<K, Claim<V>> claimed = new IdentityHashMap<>(4);

    private record Claim<V>(Thread maker, V value) {}

    public SharedAttachments() {
        super(0);
    }

    /** What is stored now. It never changes. */
    public Map<K, V> snapshot() {
        return Collections.unmodifiableMap(current);
    }

    /**
     * For "read, and store a default if there is none", whose two steps another thread can come between. The
     * caller stores {@code value} if this returns null, then calls {@link #firstStored}. Otherwise the
     * returned value is the one that everybody else has too.
     */
    public synchronized @Nullable V claimFirst(K key, V value) {
        V stored = current.get(key);
        if (stored != null) return stored;
        Claim<V> claim = claimed.get(key);
        if (claim != null) return claim.value;
        claimed.put(key, new Claim<>(Thread.currentThread(), value));
        return null;
    }

    /** Cleanup after a failed store must not release a new reservation made during a listener. */
    public synchronized void firstStored(K key) {
        Claim<V> claim = claimed.get(key);
        if (claim != null && claim.maker == Thread.currentThread()) claimed.remove(key);
    }

    /** Takes over the content of a loaded map. */
    public synchronized void load(Map<K, V> loaded) {
        current = new IdentityHashMap<>(loaded);
    }

    @SuppressWarnings("unchecked")
    private IdentityHashMap<K, V> copy() {
        return (IdentityHashMap<K, V>) current.clone();
    }

    @Override
    public synchronized @Nullable V put(K key, V value) {
        IdentityHashMap<K, V> next = copy();
        V old = next.put(key, value);
        current = next;
        // A listener may remove this value and immediately ask for a new default.
        if (!claimed.isEmpty()) firstStored(key);
        return old;
    }

    @Override
    public synchronized @Nullable V putIfAbsent(K key, V value) {
        V old = current.get(key);
        if (old == null) put(key, value);
        return old;
    }

    @Override
    public synchronized void putAll(Map<? extends K, ? extends V> values) {
        IdentityHashMap<K, V> next = copy();
        next.putAll(values);
        current = next;
    }

    @Override
    public synchronized @Nullable V remove(Object key) {
        if (!current.containsKey(key)) return null;
        IdentityHashMap<K, V> next = copy();
        V old = next.remove(key);
        current = next;
        return old;
    }

    @Override
    public synchronized boolean remove(Object key, Object value) {
        if (current.get(key) != value || !current.containsKey(key)) return false;
        remove(key);
        return true;
    }

    @Override
    public synchronized @Nullable V replace(K key, V value) {
        return current.containsKey(key) ? put(key, value) : null;
    }

    @Override
    public synchronized boolean replace(K key, V oldValue, V newValue) {
        if (current.get(key) != oldValue || !current.containsKey(key)) return false;
        put(key, newValue);
        return true;
    }

    @Override
    public void replaceAll(BiFunction<? super K, ? super V, ? extends V> function) {
        // The function is not called under the monitor.
        ConcurrentMap.super.replaceAll(function);
    }

    @Override
    public synchronized void clear() {
        current = new IdentityHashMap<>(4);
    }

    @Override
    public @Nullable V get(Object key) {
        return current.get(key);
    }

    @Override
    public boolean containsKey(Object key) {
        return current.containsKey(key);
    }

    @Override
    public boolean containsValue(Object value) {
        return current.containsValue(value);
    }

    @Override
    public int size() {
        return current.size();
    }

    @Override
    public boolean isEmpty() {
        return current.isEmpty();
    }

    @Override
    public void forEach(BiConsumer<? super K, ? super V> action) {
        current.forEach(action);
    }

    @Override
    public Set<K> keySet() {
        return snapshot().keySet();
    }

    @Override
    public Collection<V> values() {
        return snapshot().values();
    }

    @Override
    public Set<Map.Entry<K, V>> entrySet() {
        return snapshot().entrySet();
    }

    @Override
    public boolean equals(Object other) {
        return other == this || current.equals(other instanceof SharedAttachments<?, ?> shared ? shared.current : other);
    }

    @Override
    public int hashCode() {
        return current.hashCode();
    }

    /** An ordinary map with the content of this moment. */
    @Override
    public Object clone() {
        return current.clone();
    }
}
