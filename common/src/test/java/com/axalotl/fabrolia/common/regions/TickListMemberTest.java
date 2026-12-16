package com.axalotl.fabrolia.common.regions;

import it.unimi.dsi.fastutil.ints.Int2ObjectLinkedOpenHashMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** The list numbers order members exactly like the linked map EntityTickList keeps them in. */
class TickListMemberTest {
    private static final class Member implements TickListMember {
        final int id;
        final AtomicReference<Place> place = new AtomicReference<>();

        Member(int id) { this.id = id; }

        @Override public AtomicReference<Place> fabrolia$tickListPlace() { return place; }
        @Override public String toString() { return "Member" + id + "@" + System.identityHashCode(this); }
    }

    /** The mixin's put and remove, around the same map type. */
    private static final class TickList {
        final Int2ObjectLinkedOpenHashMap<Member> active = new Int2ObjectLinkedOpenHashMap<>();
        long lastSeq;

        void add(Member member) {
            Member previous = active.put(member.id, member);
            lastSeq = TickListMember.put(this, lastSeq, previous, member);
        }

        void remove(Member member) {
            Member removed = active.remove(member.id);
            if (removed != null) TickListMember.leave(removed, this);
        }

        List<Member> byNumber(List<Member> candidates) {
            List<Member> listed = new ArrayList<>();
            for (Member m : candidates) if (TickListMember.seq(m, this) != 0L) listed.add(m);
            listed.sort(Comparator.comparingLong(m -> TickListMember.seq(m, this)));
            return listed;
        }
    }

    @ParameterizedTest(name = "seed {0}")
    @ValueSource(longs = {1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L})
    void numbersFollowTheLinkedMapThroughAddsRemovalsReputsAndReplacements(long seed) {
        Random random = new Random(seed);
        TickList list = new TickList();
        List<Member> everyone = new ArrayList<>();
        for (int step = 0; step < 5_000; step++) {
            int op = random.nextInt(4);
            int id = random.nextInt(200);
            Member current = list.active.get(id);
            Member member;
            if (op == 0 || current == null) {
                // A fresh object: a new key goes to the tail, an existing key is replaced in place.
                member = new Member(id);
                everyone.add(member);
                list.add(member);
            } else if (op == 1) {
                list.add(current); // re-put keeps the place
            } else {
                list.remove(current);
                if (op == 3) list.add(current); // re-add goes to the tail
            }
            assertEquals(new ArrayList<>(list.active.values()), list.byNumber(everyone), "step " + step);
        }
    }

    @Test
    void anotherListsPlaceSurvivesALateLeave() {
        TickList a = new TickList();
        TickList b = new TickList();
        Member member = new Member(1);
        a.add(member);
        b.add(member); // entered b before a's removal ran
        a.remove(member);
        assertEquals(0L, TickListMember.seq(member, a));
        assertEquals(1L, TickListMember.seq(member, b));
        assertEquals(List.of(member), b.byNumber(List.of(member)));
    }

    @Test
    void aMemberWithoutItsPlaceFailsLoud() {
        TickList list = new TickList();
        Member member = new Member(1);
        list.add(member);
        member.place.set(null);
        assertThrows(IllegalStateException.class, () -> list.add(member));
        assertThrows(IllegalStateException.class, () -> list.add(new Member(1)));
    }
}
