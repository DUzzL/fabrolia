package com.axalotl.fabrolia.common.compat;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Concurrent replacements for plain collections another mod keeps for the whole server.
 * {@link ModSharedState} inserts the calls where that mod stores the collection in its field.
 *
 * <p>A map or set stays iterable while another thread changes it; its iterator still
 * supports {@code remove}. Like the map it replaces, it answers a lookup of {@code null}
 * with "absent". It rejects null keys and values on insertion, which none of the mods in
 * the table do.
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

    private static final class SharedMap<K, V> extends ConcurrentHashMap<K, V> {

        SharedMap(Map<K, V> content) {
            super(content);
        }

        @Override
        public V get(Object key) {
            return key == null ? null : super.get(key);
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
