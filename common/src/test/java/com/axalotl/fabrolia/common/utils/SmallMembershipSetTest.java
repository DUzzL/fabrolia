package com.axalotl.fabrolia.common.utils;

import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.schedule.Activity;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.lang.reflect.Constructor;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.ConcurrentModificationException;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The live activity and tag sets must be indistinguishable from the HashSet they replace. */
class SmallMembershipSetTest {
    /** Equal but distinct instances, colliding hashes, hash 0, a foreign type, and null, which HashSet allows. */
    private static List<Object> activities;
    private static List<Object> tags;

    @BeforeAll
    static void bootstrap() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        activities = Arrays.asList(Activity.CORE, Activity.REST, Activity.IDLE, Activity.WORK,
                activity(Activity.CORE.getName()), activity(Activity.REST.getName()),
                activity("Aa"), activity("BB"), null);
        tags = Arrays.asList("boss", new String("boss"), "Aa", "BB", "", "marker", new Foreign(1), null);
    }

    @Test
    void everyMutationMatchesHashSetInResultMembershipAndOrder() throws Exception {
        for (List<Object> universe : List.of(activities, tags, tags.subList(0, 6))) {
            for (int seed = 0; seed < 200; seed++) {
                Random random = new Random(seed);
                Set<Object> expected = new HashSet<>();
                Set<Object> actual = new SmallMembershipSet<>();
                for (int step = 0; step < 200; step++) {
                    int operation = random.nextInt(9);
                    Object one = universe.get(random.nextInt(universe.size()));
                    Object other = universe.get(random.nextInt(universe.size()));
                    String at = "seed " + seed + " step " + step + " operation " + operation;
                    assertEquals(apply(expected, operation, one, other), apply(actual, operation, one, other), at);
                    assertMatches(expected, actual, at);
                }
            }
        }
    }

    @Test
    void membersPastTheFieldsStayVisibleWhileOthersLeave() {
        Set<Object> expected = new HashSet<>();
        Set<Object> actual = new SmallMembershipSet<>();
        for (Set<Object> set : List.of(expected, actual)) {
            set.addAll(List.of("a", "b", "c", "d"));
            set.remove("a");
            set.remove("b");
        }
        assertMatches(expected, actual, "fields freed");
        for (String member : List.of("a", "b", "c", "d", "e")) {
            assertEquals(expected.contains(member), actual.contains(member), member);
        }
        for (Set<Object> set : List.of(expected, actual)) {
            set.removeIf(member -> true);
            set.add("e");
        }
        for (String member : List.of("a", "b", "c", "d", "e")) {
            assertEquals(expected.contains(member), actual.contains(member), "refilled " + member);
        }
    }

    @Test
    void foreignKeysAndMembersAreHashedAndComparedAsOftenAsByHashSet() {
        assertEquals(foreignCalls(new HashSet<>()), foreignCalls(new SmallMembershipSet<>()));
    }

    private static List<Integer> foreignCalls(Set<Object> set) {
        // Collides with "Aa" and "BB" without being equal to them.
        Foreign key = new Foreign("Aa".hashCode());
        Foreign member = new Foreign("Aa".hashCode());
        List<Integer> calls = new ArrayList<>();
        Runnable count = () -> {
            calls.add(key.calls);
            calls.add(member.calls);
        };
        set.add("Aa");
        set.contains(key);
        count.run();
        set.remove(key);
        count.run();
        set.add(member);
        count.run();
        set.contains("BB");
        set.contains(member);
        count.run();
        set.remove("Aa");
        count.run();
        set.remove(member);
        count.run();
        return calls;
    }

    @Test
    void aForeignMemberWhoseHashChangedIsLostAsInHashSet() {
        Set<Object> expected = new HashSet<>();
        Set<Object> actual = new SmallMembershipSet<>();
        for (Set<Object> set : List.of(expected, actual)) {
            Foreign member = new Foreign(1);
            set.add(member);
            member.hash = 2;
            assertFalse(set.contains(member));
        }
    }

    @Test
    void iteratorStaysFailFastAndRejectsAnIllegalRemove() {
        Set<Object> set = new SmallMembershipSet<>();
        set.add("a");
        set.add("b");
        assertThrows(IllegalStateException.class, () -> set.iterator().remove());
        assertTrue(set.contains("a"));

        Iterator<Object> iterator = set.iterator();
        iterator.next();
        set.add("c");
        assertThrows(ConcurrentModificationException.class, iterator::next);
        assertThrows(ConcurrentModificationException.class, iterator::remove);
        for (String member : List.of("a", "b", "c")) assertTrue(set.contains(member), member);
    }

    @Test
    void everyWayToChangeTheMembersChangesTheVersion() {
        SmallMembershipSet<Object> set = new SmallMembershipSet<>();
        List<Runnable> changes = List.of(
                () -> set.add("a"),
                () -> set.addAll(List.of("b", "c")),
                () -> set.remove("a"),
                () -> {
                    Iterator<Object> members = set.iterator();
                    members.next();
                    members.remove();
                },
                () -> set.removeAll(List.of("b", "c")),
                () -> set.add("d"),
                () -> set.removeIf("d"::equals),
                () -> set.add("e"),
                () -> set.retainAll(List.of()),
                () -> set.add("f"),
                set::clear);
        for (int i = 0; i < changes.size(); i++) {
            int before = set.version();
            changes.get(i).run();
            assertNotEquals(before, set.version(), "change " + i);
        }
    }

    @Test
    void aCloneChangesOnItsOwn() {
        SmallMembershipSet<Object> set = new SmallMembershipSet<>();
        set.add("boss");
        set.add("marker");
        @SuppressWarnings("unchecked")
        Set<Object> copy = (Set<Object>) set.clone();
        copy.remove("marker");
        set.remove("boss");
        assertMatches(new HashSet<>(Set.of("marker")), set, "original");
        assertMatches(new HashSet<>(Set.of("boss")), copy, "clone");
    }

    @Test
    void serializationKeepsMembershipAndLaterChanges() throws Exception {
        for (List<String> members : List.of(List.<String>of(), List.of("boss"), List.of("boss", "marker"),
                List.of("boss", "marker", "Aa"), Arrays.asList("boss", null))) {
            // HashSet restores itself with a smaller table, so compare against a restored one.
            Set<Object> expected = roundTrip(new HashSet<>(members));
            Set<Object> original = new SmallMembershipSet<>();
            original.addAll(members);
            Set<Object> restored = roundTrip(original);
            assertInstanceOf(SmallMembershipSet.class, restored);
            assertMatches(expected, restored, "restored " + members);
            for (Set<Object> set : List.of(expected, restored)) {
                set.remove("boss");
                set.add("BB");
            }
            assertMatches(expected, restored, "changed " + members);
        }
    }

    @Test
    void onlyAFreshPlainHashSetIsReplaced() {
        assertInstanceOf(SmallMembershipSet.class, SmallMembershipSet.inPlaceOf(new HashSet<>()));
        HashSet<Object> ordered = new LinkedHashSet<>();
        assertSame(ordered, SmallMembershipSet.inPlaceOf(ordered));
        HashSet<Object> filled = new HashSet<>(Set.of("boss"));
        assertSame(filled, SmallMembershipSet.inPlaceOf(filled));
    }

    private record LookupDuringRead(Set<Object> owner) implements java.io.Serializable {
        @Override public int hashCode() { return 15; }
        @java.io.Serial private Object readResolve() { return owner.contains("a") ? "seen" : "missing"; }
    }

    @Test
    void deserializationExposesMembersAlreadyRestoredByHashSet() throws Exception {
        Set<Object> original = new SmallMembershipSet<>();
        original.add("a"); // earlier bucket than the resolving member
        original.add(new LookupDuringRead(original));
        assertEquals(Set.of("a", "seen"), roundTrip(original));
    }

    private static Object apply(Set<Object> set, int operation, Object one, Object other) {
        Collection<Object> pair = Arrays.asList(one, other);
        return switch (operation) {
            case 0, 1 -> set.add(one);
            case 2 -> set.remove(one);
            case 3 -> set.addAll(pair);
            case 4 -> set.removeAll(pair);
            case 5 -> set.retainAll(pair);
            case 6 -> set.removeIf(member -> member == one || member == other);
            case 7 -> {
                List<Object> seen = new ArrayList<>();
                for (Iterator<Object> iterator = set.iterator(); iterator.hasNext(); ) {
                    Object member = iterator.next();
                    seen.add(member);
                    if (member == one) iterator.remove();
                }
                yield seen;
            }
            default -> {
                set.clear();
                yield set.isEmpty();
            }
        };
    }

    private static void assertMatches(Set<Object> expected, Set<Object> actual, String at) {
        assertEquals(expected, actual, at);
        assertEquals(actual, expected, at);
        assertEquals(expected.hashCode(), actual.hashCode(), at);
        assertEquals(new ArrayList<>(expected), new ArrayList<>(actual), at);
        List<Object> iterated = new ArrayList<>();
        for (Object member : actual) iterated.add(member);
        assertEquals(new ArrayList<>(expected), iterated, at);
        for (List<Object> keys : List.of(activities, tags)) {
            for (Object key : keys) {
                assertEquals(expected.contains(key), actual.contains(key), at + " contains " + key);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static Set<Object> roundTrip(Set<Object> set) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(set);
        }
        try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            return (Set<Object>) in.readObject();
        }
    }

    /** An activity outside the registry, as a mod with access to the constructor would make. */
    private static Activity activity(String name) throws Exception {
        Constructor<Activity> constructor = Activity.class.getDeclaredConstructor(String.class);
        constructor.setAccessible(true);
        return constructor.newInstance(name);
    }

    /** A key type of another mod: identity equality, a hash that may change, and counted calls. */
    private static final class Foreign {
        private int hash;
        private int calls;

        Foreign(int hash) {
            this.hash = hash;
        }

        @Override
        public int hashCode() {
            calls++;
            return hash;
        }

        @Override
        public boolean equals(Object other) {
            calls++;
            return this == other;
        }
    }
}
