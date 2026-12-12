package com.axalotl.fabrolia.common.parallelised.utils;

import org.junit.jupiter.api.Test;

import java.util.Iterator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Regression for ServerPlayer's cross-thread, cross-dimension pearl registry. */
class ConcurrentIdentitySetTest {

    @Test
    void mutableEntityStyleHashCannotStrandAnEntry() {
        ConcurrentIdentitySet<MutableId> set = new ConcurrentIdentitySet<>();
        MutableId pearl = new MutableId(41);

        assertTrue(set.add(pearl));
        pearl.id = 9001; // staged cross-dimension publication assigns a new entity id

        assertTrue(set.contains(pearl));
        assertTrue(set.remove(pearl));
        assertTrue(set.isEmpty());
    }

    @Test
    void equalRuntimeIdsDoNotMergeSourceAndDestinationObjects() {
        ConcurrentIdentitySet<MutableId> set = new ConcurrentIdentitySet<>();
        MutableId source = new MutableId(77);
        MutableId destination = new MutableId(77);

        assertTrue(set.add(source));
        assertTrue(set.add(destination));
        assertEquals(2, set.size(),
                "cross-dimension source and destination overlap as distinct lifecycle objects");

        assertTrue(set.remove(source));
        assertFalse(set.contains(source));
        assertTrue(set.contains(destination));
    }

    @Test
    void iteratorRemovalStillUsesIdentityAfterIdMutation() {
        ConcurrentIdentitySet<MutableId> set = new ConcurrentIdentitySet<>();
        MutableId pearl = new MutableId(5);
        set.add(pearl);

        Iterator<MutableId> iterator = set.iterator();
        assertEquals(pearl, iterator.next());
        pearl.id = 6;
        iterator.remove();

        assertTrue(set.isEmpty());
    }

    @Test
    void cachedAndOrdinaryElementsKeepDistinctMembershipWhenIdsChange() {
        ConcurrentIdentitySet<MutableId> set = new ConcurrentIdentitySet<>();
        MutableId source = new CachedKeyId(77);
        MutableId destination = new CachedKeyId(77);
        MutableId ordinary = new MutableId(77);

        assertTrue(set.add(source));
        assertTrue(set.add(destination));
        assertTrue(set.add(ordinary));

        source.id = 9001;
        assertTrue(set.contains(source));
        assertFalse(set.add(source));
        assertTrue(set.remove(source));
        assertFalse(set.contains(source));
        assertTrue(set.contains(ordinary));
        assertTrue(set.remove(ordinary));
        assertFalse(set.contains(ordinary));
        assertSame(destination, set.iterator().next());
    }

    @Test
    void removingCachedElementFromOneSetDoesNotRemoveItFromAnother() {
        ConcurrentIdentitySet<MutableId> first = new ConcurrentIdentitySet<>();
        ConcurrentIdentitySet<MutableId> second = new ConcurrentIdentitySet<>();
        MutableId pearl = new CachedKeyId(5);

        assertTrue(first.add(pearl));
        assertTrue(second.add(pearl));

        Iterator<MutableId> iterator = first.iterator();
        assertSame(pearl, iterator.next());
        pearl.id = 6;
        iterator.remove();

        assertFalse(first.contains(pearl));
        assertTrue(second.contains(pearl));
        assertTrue(first.add(pearl));
        assertTrue(second.remove(pearl));
        assertTrue(second.isEmpty());
        assertTrue(first.contains(pearl));
    }

    @Test
    void foreignKeyCannotAccessOrModifyAnotherElement() {
        ConcurrentIdentitySet<Object> set = new ConcurrentIdentitySet<>();
        String victim = "another element";
        ConcurrentIdentitySet.IdentityKey<String> foreignKey = new ConcurrentIdentitySet.IdentityKey<>(victim);
        ConcurrentIdentitySet.Keyed impostor = () -> foreignKey;

        assertThrows(IllegalArgumentException.class, () -> set.add(impostor));
        assertTrue(set.isEmpty());

        assertTrue(set.add(victim));
        assertThrows(IllegalArgumentException.class, () -> set.contains(impostor));
        assertThrows(IllegalArgumentException.class, () -> set.remove(impostor));
        assertTrue(set.remove(victim));
        assertTrue(set.isEmpty());
    }

    /** Mirrors Minecraft Entity's equals/hashCode dependence on a mutable id. */
    private static class MutableId {
        private int id;

        private MutableId(int id) {
            this.id = id;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof MutableId value && value.id == id;
        }

        @Override
        public int hashCode() {
            return id;
        }
    }

    private static final class CachedKeyId extends MutableId implements ConcurrentIdentitySet.Keyed {
        private final ConcurrentIdentitySet.IdentityKey<CachedKeyId> key = new ConcurrentIdentitySet.IdentityKey<>(this);

        private CachedKeyId(int id) {
            super(id);
        }

        @Override
        public ConcurrentIdentitySet.IdentityKey<?> fabrolia$identityKey() {
            return key;
        }
    }
}
