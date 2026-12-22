package com.axalotl.fabrolia.common.compat;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Concurrent replacements for plain collections another mod keeps for the whole server.
 * {@link ModSharedState} inserts the calls where that mod stores the collection in its field.
 *
 * <p>A map or set stays iterable while another thread changes it; its iterator still
 * supports {@code remove}. Like the map it replaces, it answers a lookup of {@code null}
 * with "absent". It rejects null keys on insertion, which none of the mods in the table
 * use, and does not keep an entry without a value.
 */
public final class SharedCollections {

    private SharedCollections() {
    }

    public static <K, V> Map<K, V> sharedMap(Map<K, V> map) {
        if (map == null || map instanceof ConcurrentMap) {
            return map;
        }
        if (map instanceof WeakHashMap) {
            // No concurrent map with weak keys exists in the JDK. Entries must keep
            // disappearing with their key, so this one is locked instead.
            return Collections.synchronizedMap(map);
        }
        return new SharedMap<>(map);
    }

    public static <E> Set<E> sharedSet(Set<E> set) {
        if (set == null || set instanceof ConcurrentHashMap.KeySetView) {
            return set;
        }
        Set<E> shared = Collections.newSetFromMap(new SharedMap<>(Map.of()));
        shared.addAll(set);
        return shared;
    }

    public static <E> List<E> sharedList(List<E> list) {
        return list == null ? null : Collections.synchronizedList(list);
    }

    public static <E> List<E> copyOnWrite(List<E> list) {
        return list == null || list instanceof CopyOnWriteArrayList ? list : new CopyOnWriteArrayList<>(list);
    }

    public static <E> Collection<E> copyOnWrite(Collection<E> collection) {
        return collection == null || collection instanceof CopyOnWriteArrayList
                ? collection : new CopyOnWriteArrayList<>(collection);
    }

    public static <E> List<E> handOff(List<E> list) {
        return list == null || list instanceof HandOffList ? list : new HandOffList<>(list);
    }

    /**
     * For code that runs through a list and then clears it. {@code clear} takes out what the last
     * iteration returned; what another thread added since then stays for the next one.
     */
    private static final class HandOffList<E> extends AbstractList<E> {
        private final List<E> waiting;
        private int taken;

        HandOffList(List<E> content) {
            waiting = new ArrayList<>(content);
        }

        @Override
        public synchronized boolean add(E element) {
            return waiting.add(element);
        }

        @Override
        public synchronized E get(int index) {
            return waiting.get(index);
        }

        @Override
        public synchronized int size() {
            return waiting.size();
        }

        @Override
        public synchronized Iterator<E> iterator() {
            taken = waiting.size();
            return new ArrayList<>(waiting).iterator();
        }

        @Override
        public synchronized void clear() {
            waiting.subList(0, taken).clear();
            taken = 0;
        }
    }

    private static final class SharedMap<K, V> extends ConcurrentHashMap<K, V> {

        SharedMap(Map<K, V> content) {
            super(content);
        }

        @Override
        public V get(Object key) {
            return key == null ? null : super.get(key);
        }

        @Override
        public V put(K key, V value) {
            return value == null ? remove(key) : super.put(key, value);
        }

        @Override
        public V getOrDefault(Object key, V defaultValue) {
            return key == null ? defaultValue : super.getOrDefault(key, defaultValue);
        }

        @Override
        public boolean containsKey(Object key) {
            return key != null && super.containsKey(key);
        }

        @Override
        public V remove(Object key) {
            return key == null ? null : super.remove(key);
        }
    }
}
