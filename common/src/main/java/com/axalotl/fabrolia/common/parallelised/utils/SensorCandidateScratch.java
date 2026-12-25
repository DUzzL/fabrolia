package com.axalotl.fabrolia.common.parallelised.utils;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Internal snapshot storage shared by the nearest-living and nearest-item sensors. */
public final class SensorCandidateScratch {
    private static final int MAX_RETAINED = 256;
    /** A dense crowd puts over a thousand bodies into one sensor box. */
    private static final int MAX_RETAINED_GATHER = 4096;
    private static final Object[] EMPTY = {};
    // Null while borrowed: a coordinate or sensor hook can tick another sensor on this thread.
    private static final ThreadLocal<Object[]> IDLE = ThreadLocal.withInitial(() -> EMPTY);
    private static final ThreadLocal<Gather> IDLE_GATHER = new ThreadLocal<>();
    private static final FastBitRadixSort SORTER = new FastBitRadixSort();

    private SensorCandidateScratch() {}

    @FunctionalInterface
    public interface SortedAction<B extends LivingEntity, R> {
        R apply(Object[] candidates, int size, ServerLevel level, B body);
    }

    /**
     * The entities {@code getEntitiesOfClass(LivingEntity.class, box, e != body && e.isAlive())}
     * returns, in the stable order vanilla's sort by {@code body.distanceToSqr} leaves them.
     * The query appends to reused arrays and each distance is taken as its entity arrives.
     */
    public static NearestLivingCandidates nearestLiving(ServerLevel level, AABB box, LivingEntity body) {
        Gather gather = IDLE_GATHER.get();
        if (gather == null) gather = new Gather();
        else IDLE_GATHER.set(null);
        try {
            gather.origin = body.position();
            level.getEntities(EntityTypeTest.forClass(LivingEntity.class), box,
                    e -> e != body && e.isAlive(), gather);
            int size = gather.size;
            SORTER.sortKeyed(gather.entities, gather.keys, size);
            NearestLivingCandidates sorted = new NearestLivingCandidates(size);
            for (int i = 0; i < size; i++) sorted.add((LivingEntity) gather.entities[i]);
            return sorted;
        } finally {
            if (gather.entities.length <= MAX_RETAINED_GATHER) {
                Arrays.fill(gather.entities, 0, gather.size, null);
                gather.size = 0;
                gather.origin = null;
                IDLE_GATHER.set(gather);
            }
        }
    }

    /** The action must not retain the array. Only its first {@code size} elements are candidates. */
    public static <B extends LivingEntity, R> R withSortedSnapshot(
            List<?> list, boolean ownsList, ServerLevel level, B body, SortedAction<B, R> action) {
        // A fresh vanilla query builds an ArrayList. Do not expose scratch or add list
        // observations to provider results or modded implementations (including subclasses).
        if (ownsList && list.getClass() == ArrayList.class) {
            int size = list.size();
            if (size <= MAX_RETAINED) {
                Object[] scratch = IDLE.get();
                if (scratch != null) {
                    if (scratch.length < size) scratch = new Object[size];
                    IDLE.set(null);
                    try {
                        Object[] snapshot = list.toArray(scratch);
                        return sortAndApply(snapshot, snapshot == scratch ? size : snapshot.length, level, body, action);
                    } finally {
                        Arrays.fill(scratch, 0, size, null);
                        IDLE.set(scratch);
                    }
                }
            }
        }
        Object[] snapshot = list.toArray();
        return sortAndApply(snapshot, snapshot.length, level, body, action);
    }

    private static <B extends LivingEntity, R> R sortAndApply(
            Object[] candidates, int size, ServerLevel level, B body, SortedAction<B, R> action) {
        SORTER.sort(candidates, size, body.position());
        return action.apply(candidates, size, level, body);
    }

    /** The query's output list: it only ever appends. */
    private static final class Gather extends AbstractList<Entity> {
        private Object[] entities = new Object[64];
        private long[] keys = new long[64];
        private int size;
        private Vec3 origin;

        @Override
        public boolean add(Entity entity) {
            if (size == entities.length) {
                entities = Arrays.copyOf(entities, size * 2);
                keys = Arrays.copyOf(keys, size * 2);
            }
            keys[size] = DenseDistanceOrder.squaredBits(
                    entity.getX() - origin.x, entity.getY() - origin.y, entity.getZ() - origin.z);
            entities[size++] = entity;
            return true;
        }

        @Override
        public Entity get(int index) {
            return (Entity) entities[java.util.Objects.checkIndex(index, size)];
        }

        @Override
        public int size() {
            return size;
        }
    }
}
