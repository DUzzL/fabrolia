package com.axalotl.fabrolia.common.parallelised.utils;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import net.caffeinemc.mods.lithium.common.entity.EntityClassGroup;
import net.caffeinemc.mods.lithium.common.entity.pushable.EntityPushablePredicate;
import net.caffeinemc.mods.lithium.common.entity.pushable.PushableEntityClassGroup;
import net.caffeinemc.mods.lithium.common.world.WorldHelper;
import net.caffeinemc.mods.lithium.common.world.chunk.ClassGroupFilterableList;
import net.caffeinemc.mods.lithium.mixin.util.accessors.EntitySectionAccessor;
import net.minecraft.SharedConstants;
import net.minecraft.core.SectionPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.ClassInstanceMultiMap;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySelector;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.animal.cow.Cow;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.level.entity.Visibility;
import net.minecraft.world.phys.AABB;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Exercises the query the server duck calls, with the same ordered class-group cache. */
class FabroliaPushableEntityQueryTest {
    private static final AABB BOX = new AABB(-16.5, -0.5, -0.5, -15.5, 0.5, 0.5);

    @BeforeAll
    static void bootstrapMinecraft() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void filtersBeforeTheExactSelectorAndKeepsSignedSectionAndInsertionOrder() throws Exception {
        var storage = new EntitySectionStorage<>(Entity.class, key -> Visibility.TICKING);
        var west = section(storage, -2, -1, -1, Visibility.TICKING);
        var positiveYZ = section(storage, -1, 0, 0, Visibility.TICKING);
        var negativeYZ = section(storage, -1, -1, -1, Visibility.TRACKED);
        var hidden = section(storage, -1, -1, 0, Visibility.HIDDEN);
        var unvisited = section(storage, -3, -1, -1, Visibility.TICKING);

        Entity pusher = cow(0, BOX, false);
        Entity first = cow(6, BOX, false);
        Entity rejected = cow(5, BOX, false);
        west.add(first);
        west.add(pusher);
        west.add(rejected);
        west.add(cow(3, new AABB(-17, -0.5, -0.5, BOX.minX, 0.5, 0.5), false));
        west.add(cow(4, BOX, true));
        Entity second = cow(2, BOX, false);
        Entity third = cow(1, BOX, false);
        positiveYZ.add(second);
        negativeYZ.add(third);
        hidden.add(cow(7, BOX, false));
        unvisited.add(cow(8, BOX, false));

        var visited = new ArrayList<Entity>();
        Predicate<Entity> selector = EntityPushablePredicate.and(EntitySelector.NO_SPECTATORS, entity -> {
            visited.add(entity);
            return entity != rejected;
        });
        assertEquals(List.of(first, second, third), query(storage, pusher, selector));
        assertEquals(List.of(first, rejected, second, third), visited);
    }

    @Test
    void reentrantQueryAndLaterMembershipChangesDoNotRewriteRetainedResults() throws Exception {
        var storage = new EntitySectionStorage<>(Entity.class, key -> Visibility.TICKING);
        var section = section(storage, -1, -1, -1, Visibility.TICKING);
        Entity pusher = cow(0, BOX, false);
        Entity first = cow(1, BOX, false);
        Entity departing = cow(2, BOX, false);
        Entity replacement = cow(3, BOX, false);
        section.add(first);
        section.add(departing);
        var inner = new AtomicReference<List<Entity>>();

        var outer = query(storage, pusher, entity -> {
            if (entity == first) {
                section.remove(departing);
                section.add(replacement);
                inner.set(query(storage, pusher, candidate -> true));
            }
            return true;
        });
        section.remove(first);
        assertEquals(List.of(replacement), query(storage, pusher, candidate -> true));
        assertEquals(List.of(first, departing), outer);
        assertEquals(List.of(first, replacement), inner.get());
        outer.clear();
        assertEquals(List.of(replacement), query(storage, pusher, candidate -> true));
    }

    private static List<Entity> query(EntitySectionStorage<Entity> storage, Entity pusher,
                                      Predicate<? super Entity> selector) {
        return WorldHelper.getEntitiesOfEntityGroupWithoutDragonPieces(
                storage, pusher, PushableEntityClassGroup.MAYBE_PUSHABLE, BOX, selector);
    }

    /** Unit tests do not apply mixins; supply their ducks on the actual section storage. */
    private static final class IndexedSection extends EntitySection<Entity> implements EntitySectionAccessor<Entity> {
        private final IndexedMembers members = new IndexedMembers();

        private IndexedSection(Visibility visibility) throws ReflectiveOperationException {
            super(Entity.class, visibility);
            var field = EntitySection.class.getDeclaredField("storage");
            field.setAccessible(true);
            field.set(this, members);
        }

        @Override public ClassInstanceMultiMap<Entity> getCollection() { return members; }
    }

    private static final class IndexedMembers extends ClassInstanceMultiMap<Entity>
            implements ClassGroupFilterableList<Entity> {
        private final LithiumGroupSnapshotCache<Entity> cache = new LithiumGroupSnapshotCache<>();

        private IndexedMembers() { super(Entity.class); }

        @Override
        public synchronized boolean add(Entity entity) {
            if (!super.add(entity)) return false;
            cache.afterAdd(entity);
            return true;
        }

        @Override
        public synchronized boolean remove(Object entity) {
            if (!super.remove(entity)) return false;
            cache.afterRemove(entity);
            return true;
        }

        @Override
        public Collection<Entity> lithium$getAllOfGroupType(EntityClassGroup group) {
            return cache.getOrCreate(group, this, getAllInstances());
        }
    }

    private static IndexedSection section(EntitySectionStorage<Entity> storage, int x, int y, int z,
                                          Visibility visibility) throws ReflectiveOperationException {
        long key = SectionPos.asLong(x, y, z);
        storage.getOrCreateSection(key);
        var field = EntitySectionStorage.class.getDeclaredField("sections");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        var sections = (Long2ObjectMap<EntitySection<Entity>>) field.get(storage);
        var section = new IndexedSection(visibility);
        sections.put(key, section);
        return section;
    }

    private static Entity cow(int id, AABB box, boolean spectator) throws ReflectiveOperationException {
        var field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        var cow = (TestCow) ((sun.misc.Unsafe) field.get(null)).allocateInstance(TestCow.class);
        cow.setId(id);
        cow.setBoundingBox(box);
        cow.spectator = spectator;
        return cow;
    }

    private static final class TestCow extends Cow {
        private boolean spectator;

        private TestCow() { super(EntityTypes.COW, null); }

        @Override public EntityType<?> getType() { return EntityTypes.COW; }
        @Override public boolean isSpectator() { return spectator; }
    }
}
