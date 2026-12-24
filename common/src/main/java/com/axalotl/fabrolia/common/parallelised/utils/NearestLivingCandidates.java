package com.axalotl.fabrolia.common.parallelised.utils;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntList;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.npc.villager.Villager;

import java.io.Serial;
import java.util.ArrayList;
import java.util.Collections;
import java.util.ConcurrentModificationException;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.function.Predicate;

/** One owned, distance-ordered sensor snapshot, shared by the two nearby-entity memories. */
public final class NearestLivingCandidates extends ArrayList<LivingEntity> {
    @Serial private static final long serialVersionUID = 1L;

    // Read-only after publication. As with ArrayList, mutations require exclusive access.
    private transient volatile IntList nonVillagers;
    private transient int indexedModCount;
    private transient boolean hasSubList;

    public NearestLivingCandidates(int size) {
        super(size);
    }

    /** The crowd player-lookup call site already rejects exact vanilla villagers. */
    public record WithoutVillagers(Predicate<LivingEntity> delegate) implements Predicate<LivingEntity> {
        @Override
        public boolean test(LivingEntity candidate) {
            return candidate.getClass() != Villager.class && delegate.test(candidate);
        }
    }

    /** An ordered superset of non-villagers, with no position or visibility checks. */
    public Iterator<LivingEntity> withoutVillagers() {
        if (hasSubList) return iterator();
        IntList indexes = nonVillagers;
        if (indexes == null || indexedModCount != modCount) {
            indexes = null;
            for (int i = 0, size = size(); i < size; i++) {
                LivingEntity candidate = get(i);
                if (candidate != null && candidate.getClass() == Villager.class) continue;
                if (indexes == null) indexes = new IntArrayList(1);
                indexes.add(i);
            }
            indexedModCount = modCount;
            nonVillagers = indexes = indexes == null ? IntList.of() : indexes;
        }
        if (indexes.isEmpty()) return Collections.emptyIterator();
        return indexes.size() == size() ? iterator() : new SparseIterator(indexes);
    }

    @Override
    public LivingEntity set(int index, LivingEntity entity) {
        LivingEntity previous = super.set(index, entity);
        nonVillagers = null;
        return previous;
    }

    @Override
    public List<LivingEntity> subList(int fromIndex, int toIndex) {
        List<LivingEntity> view = super.subList(fromIndex, toIndex);
        // ArrayList.SubList.set writes directly into the root's storage, bypassing both set and modCount.
        hasSubList = true;
        nonVillagers = null;
        return view;
    }

    private final class SparseIterator implements Iterator<LivingEntity> {
        private final IntList indexes;
        private final int expectedModCount = modCount;
        private int next;
        private int cursor;

        private SparseIterator(IntList indexes) {
            this.indexes = indexes;
        }

        @Override
        public boolean hasNext() {
            if (modCount != expectedModCount || nonVillagers != indexes) return cursor != size();
            return next < indexes.size();
        }

        @Override
        public LivingEntity next() {
            if (modCount != expectedModCount) throw new ConcurrentModificationException();
            if (nonVillagers == indexes) {
                if (next >= indexes.size()) throw new NoSuchElementException();
                cursor = indexes.getInt(next++);
            }
            // A live predicate or visibility check can set a later slot. Resume the full scan
            // at the next vanilla position so its replacement is tested in the same call.
            if (cursor >= size()) throw new NoSuchElementException();
            return get(cursor++);
        }
    }
}
