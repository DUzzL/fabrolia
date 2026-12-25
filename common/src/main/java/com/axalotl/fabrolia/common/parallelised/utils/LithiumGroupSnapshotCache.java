package com.axalotl.fabrolia.common.parallelised.utils;

import net.caffeinemc.mods.lithium.common.entity.EntityClassGroup;
import net.minecraft.world.entity.Entity;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/** Internal cache for one ClassInstanceMultiMap, whose monitor serializes membership changes. */
public final class LithiumGroupSnapshotCache<T> {
    private volatile ConcurrentHashMap<EntityClassGroup, Slot<T>> groups;
    private volatile Slot<T> first;
    private volatile Slot<T> second;

    private static final class Slot<T> {
        final EntityClassGroup group;
        volatile OrderedGroupSnapshot<T> snapshot;

        Slot(EntityClassGroup group, OrderedGroupSnapshot<T> snapshot) {
            this.group = group;
            this.snapshot = snapshot;
        }
    }

    private Slot<T> directSlot(EntityClassGroup group) {
        Slot<T> slot = first;
        if (slot != null && slot.group == group) return slot;
        slot = second;
        return slot != null && slot.group == group ? slot : null;
    }

    private ConcurrentHashMap<EntityClassGroup, Slot<T>> groupMap() {
        var map = groups;
        if (map != null) return map;
        // Only creation of the empty map uses this monitor; no caller or owner
        // lock is entered here. Even the first external key uses CHM's hash path.
        synchronized (this) {
            map = groups;
            if (map == null) groups = map = new ConcurrentHashMap<>();
            return map;
        }
    }

    public OrderedGroupSnapshot<T> getOrCreate(EntityClassGroup group, Object owner, List<T> allInstances) {
        Slot<T> hit = directSlot(group);
        if (hit != null) return hit.snapshot;
        Objects.requireNonNull(group);
        var map = groupMap();
        hit = map.get(group);
        if (hit != null) return hit.snapshot;
        synchronized (owner) {
            hit = map.get(group);
            if (hit != null) return hit.snapshot;
            OrderedGroupSnapshot<T> snapshot = createSnapshot(group, allInstances);
            if (group.getClass() != EntityClassGroup.class) {
                // Preserve CHM put's exact key callbacks for external groups.
                // They have no direct reference, so publish the complete value
                // with one replacement, even after a nested same-key publish.
                map.put(group, new Slot<>(group, snapshot));
                return snapshot;
            }

            // contains may have recursively published this key or another key.
            // Make the outer successful value win without replacing a live slot.
            hit = directSlot(group);
            if (hit != null) {
                hit.snapshot = snapshot;
            } else {
                Slot<T> added = new Slot<>(group, snapshot);
                hit = map.putIfAbsent(group, added);
                if (hit != null) {
                    hit.snapshot = snapshot;
                } else {
                    if (first == null) first = added;
                    else if (second == null) second = added;
                }
            }
            return snapshot;
        }
    }

    private OrderedGroupSnapshot<T> createSnapshot(EntityClassGroup group, List<T> allInstances) {
        Object[] members = new Object[allInstances.size()];
        int size = 0;
        for (T candidate : allInstances) {
            if (candidate != null && group.contains((Entity) candidate)) {
                if (size == members.length) members = Arrays.copyOf(members, size * 2 + 1);
                members[size++] = candidate;
            }
        }
        return OrderedGroupSnapshot.ofOwned(members, size);
    }

    /** Called under the owner monitor after updating its insertion-ordered instances. */
    public void afterAdd(T entity) {
        var map = groups;
        if (map == null || map.isEmpty()) return;
        Entity asEntity = (Entity) entity;
        for (var entry : map.entrySet()) {
            Slot<T> slot = entry.getValue();
            // The old iterator captured each value before invoking contains.
            // Read the slot at that same point, not after a possible reentry.
            OrderedGroupSnapshot<T> current = slot.snapshot;
            if (entry.getKey().contains(asEntity)) publish(entry, slot, current.with(entity));
        }
    }

    /** Called under the owner monitor after a successful removal from its instances. */
    public void afterRemove(Object entity) {
        var map = groups;
        if (map == null || map.isEmpty()) return;
        for (var entry : map.entrySet()) {
            Slot<T> slot = entry.getValue();
            OrderedGroupSnapshot<T> current = slot.snapshot;
            OrderedGroupSnapshot<T> next = current.without(entity);
            if (next != current) publish(entry, slot, next);
        }
    }

    /** Called under the owner monitor after its instances changed order. */
    public void afterReorder(List<T> allInstances) {
        var map = groups;
        if (map == null) return;
        for (var entry : map.entrySet()) {
            Slot<T> slot = entry.getValue();
            if (slot.snapshot.size() > 1) publish(entry, slot, createSnapshot(entry.getKey(), allInstances));
        }
    }

    private void publish(Map.Entry<EntityClassGroup, Slot<T>> entry, Slot<T> slot, OrderedGroupSnapshot<T> next) {
        EntityClassGroup group = entry.getKey();
        if (group.getClass() == EntityClassGroup.class) {
            slot.snapshot = next;
        } else {
            entry.setValue(new Slot<>(group, next));
        }
    }
}
