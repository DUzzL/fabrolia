package com.axalotl.fabrolia.common.parallelised.utils;

import com.axalotl.fabrolia.api.utils.ConcurrentList;
import net.caffeinemc.mods.lithium.common.entity.EntityClassGroup;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.vehicle.minecart.Minecart;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

final class LithiumGroupSnapshotCacheTest {
    @BeforeAll
    static void bootstrapMinecraft() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void cachedGroupsKeepOrderDuplicatesAndOldReaders() throws Exception {
        Entity a = entity(ItemEntity.class, 1), b = entity(Minecart.class, 2);
        Entity c = entity(ItemEntity.class, 3);
        Fixture f = new Fixture(a, b, a);
        EntityClassGroup every = new EntityClassGroup((type, entityType) -> true);
        EntityClassGroup items = new EntityClassGroup((type, entityType) -> type == ItemEntity.class);
        ExternalGroup external = new ExternalGroup(7, e -> true);
        ExternalGroup equalAlias = new ExternalGroup(7, e -> { throw new AssertionError("cached alias rescanned"); });

        var oldEvery = f.get(every);
        var oldItems = f.get(items);
        var oldExternal = f.get(external);
        assertSame(oldExternal, f.get(equalAlias));
        f.remove(a);
        f.add(c);
        assertEquals(List.of(b, a, c), f.get(every));
        assertEquals(List.of(a, c), f.get(items));
        assertEquals(List.of(b, a, c), f.get(equalAlias));
        assertEquals(List.of(a, b, a), oldEvery);
        assertEquals(List.of(a, a), oldItems);
        assertEquals(List.of(a, b, a), oldExternal);
    }

    @Test
    void reorderedMembersReachEveryCachedGroup() throws Exception {
        Entity a = entity(ItemEntity.class, 1), b = entity(Minecart.class, 2), c = entity(ItemEntity.class, 3);
        Fixture f = new Fixture(a, b, c);
        EntityClassGroup every = new EntityClassGroup((type, entityType) -> true);
        EntityClassGroup items = new EntityClassGroup((type, entityType) -> type == ItemEntity.class);
        ExternalGroup external = new ExternalGroup(7, e -> true);
        var before = f.get(every);
        f.get(items);
        f.get(external);
        f.reorder(entity -> entity == c ? 0 : entity == a ? 1 : -1);
        assertEquals(List.of(c, b, a), f.get(every));
        assertEquals(List.of(c, a), f.get(items));
        assertEquals(List.of(c, b, a), f.get(external));
        assertEquals(List.of(a, b, c), before);
    }

    @Test
    void recursiveMissKeepsNestedKeysAndOnlyOverwritesTheSameKeyOnSuccess() throws Exception {
        for (boolean failOuter : new boolean[]{false, true}) {
            Entity a = entity(ItemEntity.class, 1), b = entity(ItemEntity.class, 2);
            Fixture f = new Fixture(a);
            EntityClassGroup unrelated = new EntityClassGroup((type, entityType) -> true);
            EntityClassGroup[] group = new EntityClassGroup[1];
            boolean[] reenter = {true};
            var recursive = new AtomicReference<OrderedGroupSnapshot<Entity>>();
            var failure = new IllegalStateException("outer evaluation failed");
            group[0] = new EntityClassGroup((type, entityType) -> {
                if (reenter[0]) {
                    reenter[0] = false;
                    f.add(b);
                    recursive.set(f.get(group[0]));
                    assertEquals(List.of(a, b), f.get(unrelated));
                    if (failOuter) throw failure;
                }
                return true;
            });

            if (failOuter) assertSame(failure, assertThrows(IllegalStateException.class, () -> f.get(group[0])));
            else assertEquals(List.of(a), f.get(group[0]));
            assertEquals(failOuter ? List.of(a, b) : List.of(a), f.get(group[0]));
            assertEquals(List.of(a, b), f.get(unrelated));
            assertEquals(List.of(a, b), recursive.get());
        }
    }

    @Test
    void collidingExternalKeysMatchLegacyCallbacksAndRecursiveReplacement() throws Exception {
        assertEquals(collidingExternalReceipt(true), collidingExternalReceipt(false));
    }

    private static List<String> collidingExternalReceipt(boolean legacy) throws Exception {
        Entity first = entity(ItemEntity.class, 1), duringMiss = entity(ItemEntity.class, 2);
        Entity outer = entity(ItemEntity.class, 3), duringAdd = entity(ItemEntity.class, 4);
        Fixture f = new Fixture(legacy, first);
        var trace = new ArrayList<String>();
        var collider = new ExternalGroup(1, 7, e -> {
            trace.add("contains 1/" + e.getId());
            return true;
        });
        var group = new ExternalGroup[1];
        boolean[] cold = {true};
        group[0] = new ExternalGroup(2, 7, e -> {
            trace.add("contains 2/" + e.getId());
            if (e == first && cold[0]) {
                cold[0] = false;
                f.add(duringMiss);
                trace.add("nested miss " + ids(f.get(group[0])));
            } else if (e == outer) {
                f.add(duringAdd);
                trace.add("nested add " + ids(f.get(group[0])));
            }
            return true;
        });
        for (ExternalGroup key : List.of(collider, group[0])) {
            key.hashAction = () -> trace.add("hash " + key.key);
            key.equalsAction = other -> trace.add("equals " + key.key + "/" + other.key);
        }
        trace.add("first key " + ids(f.get(collider)));
        trace.add("outer miss " + ids(f.get(group[0])));
        f.add(outer);
        trace.add("other key after add " + ids(f.get(collider)));
        trace.add("outer add " + ids(f.get(group[0])));
        return trace;
    }

    private static List<Integer> ids(List<Entity> members) {
        return members.stream().map(Entity::getId).toList();
    }

    @Test
    void throwsBeforeFinishingTheChmEncounterPrefixDoNotRollBackIt() throws Exception {
        Entity a = entity(ItemEntity.class, 1), added = entity(ItemEntity.class, 2);
        Fixture f = new Fixture(a);
        var visits = new ArrayList<Integer>();
        var legacyOrder = new ConcurrentHashMap<ExternalGroup, Boolean>();
        var failure = new IllegalStateException("second group contains failed");
        int[] failAt = {0};
        for (int id : new int[]{3, 1, 2}) {
            var group = new ExternalGroup(id, e -> {
                if (e == added) {
                    visits.add(id);
                    if (id == failAt[0]) throw failure;
                }
                return true;
            });
            legacyOrder.put(group, true);
            assertEquals(List.of(a), f.get(group));
        }
        List<ExternalGroup> order = new ArrayList<>(legacyOrder.keySet());
        failAt[0] = order.get(1).key;
        assertSame(failure, assertThrows(IllegalStateException.class, () -> f.add(added)));
        assertEquals(List.of(order.get(0).key, order.get(1).key), visits);
        assertEquals(List.of(a, added), f.get(order.get(0)));
        assertEquals(List.of(a), f.get(order.get(1)));
        assertEquals(List.of(a), f.get(order.get(2)));
    }

    @Test
    void reentrantAddUsesEntryValueFromBeforeTheCallback() throws Exception {
        Entity a = entity(ItemEntity.class, 1), outer = entity(ItemEntity.class, 2), nested = entity(ItemEntity.class, 3);
        Fixture f = new Fixture(a);
        var inner = new AtomicReference<OrderedGroupSnapshot<Entity>>();
        ExternalGroup[] group = new ExternalGroup[1];
        group[0] = new ExternalGroup(1, e -> {
            if (e == outer) {
                f.add(nested);
                inner.set(f.get(group[0]));
            }
            return true;
        });
        assertEquals(List.of(a), f.get(group[0]));
        f.add(outer);
        assertEquals(List.of(a, nested), inner.get());
        assertEquals(List.of(a, outer), f.get(group[0]));
    }

    @Test
    void reentrantEqualsDuringRemovalUsesTheCapturedEntryValue() throws Exception {
        var first = entity(EqualityProbe.class, 1);
        Entity removed = entity(ItemEntity.class, 2), nested = entity(ItemEntity.class, 3);
        Fixture f = new Fixture(first, removed);
        EntityClassGroup group = new EntityClassGroup((type, entityType) -> true);
        assertEquals(List.of(first, removed), f.get(group));
        var inner = new AtomicReference<OrderedGroupSnapshot<Entity>>();
        synchronized (f) {
            f.instances.remove(removed);
            first.onEquals = other -> {
                if (other == removed) {
                    first.onEquals = null;
                    f.add(nested);
                    inner.set(f.get(group));
                }
            };
            f.cache.afterRemove(removed);
        }
        assertEquals(List.of(first, removed, nested), inner.get());
        assertEquals(List.of(first), f.get(group));
    }

    @Test
    void externalHashFailureStillPrecedesAnySnapshotChange() throws Exception {
        Entity a = entity(ItemEntity.class, 1), added = entity(ItemEntity.class, 2);
        Fixture f = new Fixture(a);
        ExternalGroup external = new ExternalGroup(1, e -> true);
        var failure = new IllegalArgumentException("external key hash failed");
        external.hashAction = () -> { throw failure; };
        assertThrows(NullPointerException.class, () -> f.get(null));
        assertSame(failure, assertThrows(IllegalArgumentException.class, () -> f.get(external)));
        external.hashAction = null;
        var old = f.get(external);
        external.hashAction = () -> { throw failure; };
        assertSame(failure, assertThrows(IllegalArgumentException.class, () -> f.add(added)));
        external.hashAction = null;
        assertSame(old, f.get(external));
        assertEquals(List.of(a), old);
    }

    @Test
    void publishedHitsCanReadLatestMembershipWhileOwnerMonitorIsHeld() throws Exception {
        Entity a = entity(ItemEntity.class, 1), b = entity(ItemEntity.class, 2);
        Fixture f = new Fixture(a);
        EntityClassGroup first = new EntityClassGroup((type, entityType) -> true);
        EntityClassGroup second = new EntityClassGroup((type, entityType) -> true);
        EntityClassGroup fallback = new EntityClassGroup((type, entityType) -> true);
        for (EntityClassGroup group : List.of(first, second, fallback)) assertEquals(List.of(a), f.get(group));
        try (var reader = Executors.newSingleThreadExecutor()) {
            synchronized (f) {
                f.add(b);
                var result = reader.submit(() -> List.of(f.get(first), f.get(second), f.get(fallback)));
                assertEquals(List.of(List.of(a, b), List.of(a, b), List.of(a, b)), result.get(3, TimeUnit.SECONDS));
            }
        }
    }

    private static <T extends Entity> T entity(Class<T> type, int id) throws Exception {
        Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        T entity = type.cast(((sun.misc.Unsafe) field.get(null)).allocateInstance(type));
        entity.setId(id);
        return entity;
    }

    private static final class Fixture {
        final ConcurrentList<Entity> instances = new ConcurrentList<>();
        final LithiumGroupSnapshotCache<Entity> cache;
        final LegacyGroupCache legacy;

        Fixture(Entity... entities) { this(false, entities); }

        Fixture(boolean useLegacy, Entity... entities) {
            instances.addAll(List.of(entities));
            cache = useLegacy ? null : new LithiumGroupSnapshotCache<>();
            legacy = useLegacy ? new LegacyGroupCache() : null;
        }

        OrderedGroupSnapshot<Entity> get(EntityClassGroup group) {
            return legacy == null ? cache.getOrCreate(group, this, instances) : legacy.get(group, this);
        }

        synchronized void add(Entity entity) {
            instances.add(entity);
            if (legacy == null) cache.afterAdd(entity);
            else legacy.afterAdd(entity);
        }

        synchronized void reorder(java.util.function.ToLongFunction<Entity> key) {
            if (instances.sortByKey(key)) cache.afterReorder(instances);
        }

        synchronized void remove(Entity entity) {
            if (instances.remove(entity)) cache.afterRemove(entity);
        }
    }

    /** Reference model for the previous CHM's get, put and captured entry values. */
    private static final class LegacyGroupCache {
        final ConcurrentHashMap<EntityClassGroup, OrderedGroupSnapshot<Entity>> groups = new ConcurrentHashMap<>();

        OrderedGroupSnapshot<Entity> get(EntityClassGroup group, Fixture owner) {
            var hit = groups.get(group);
            if (hit != null) return hit;
            synchronized (owner) {
                hit = groups.get(group);
                if (hit != null) return hit;
                var matching = new ArrayList<Entity>();
                for (Entity entity : owner.instances) {
                    if (group.contains(entity)) matching.add(entity);
                }
                hit = OrderedGroupSnapshot.ofOwned(matching.toArray(), matching.size());
                groups.put(group, hit);
                return hit;
            }
        }

        void afterAdd(Entity entity) {
            for (var entry : groups.entrySet()) {
                if (entry.getKey().contains(entity)) entry.setValue(entry.getValue().with(entity));
            }
        }
    }

    private static final class ExternalGroup extends EntityClassGroup {
        final int key;
        final int hash;
        final Predicate<Entity> matches;
        Runnable hashAction;
        Consumer<ExternalGroup> equalsAction;

        ExternalGroup(int key, Predicate<Entity> matches) {
            this(key, key, matches);
        }

        ExternalGroup(int key, int hash, Predicate<Entity> matches) {
            super((type, entityType) -> false);
            this.key = key;
            this.hash = hash;
            this.matches = matches;
        }

        @Override public boolean contains(Entity entity) { return matches.test(entity); }
        @Override public boolean equals(Object other) {
            if (!(other instanceof ExternalGroup group)) return false;
            if (equalsAction != null) equalsAction.accept(group);
            return key == group.key;
        }
        @Override public int hashCode() {
            if (hashAction != null) hashAction.run();
            return hash;
        }
    }

    private static final class EqualityProbe extends ItemEntity {
        Consumer<Object> onEquals;
        private EqualityProbe() { super(null, null); }
        @Override public boolean equals(Object other) {
            if (onEquals != null) onEquals.accept(other);
            return super.equals(other);
        }
        @Override public int hashCode() { return super.hashCode(); }
    }
}
