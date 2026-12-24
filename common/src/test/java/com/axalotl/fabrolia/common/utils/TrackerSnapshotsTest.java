package com.axalotl.fabrolia.common.utils;

import com.axalotl.fabrolia.api.fastutil.Int2ObjectConcurrentHashMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.IntSet;
import org.junit.jupiter.api.Test;

import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntConsumer;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

final class TrackerSnapshotsTest {
    private static final int DENSE_SIZE = 8_192;
    private static final long TIMEOUT_SECONDS = 5;

    @Test
    void classifiedLimitsRespectVanillaInsertionOrderAcrossPagesAndReinsertion() {
        java.util.function.ToLongFunction<Integer> classify = n -> n % 127 == 0 ? 1 : 2;
        var actual = Int2ObjectConcurrentHashMap.withClassifiedSnapshots(classify);
        var vanilla = new it.unimi.dsi.fastutil.ints.Int2ObjectLinkedOpenHashMap<Integer>();
        for (int i = 0; i < 513; i++) {
            int key = (i * 113) % 521;
            Integer value = i;
            actual.put(key, value);
            vanilla.put(key, value);
        }
        var old = actual.candidates(classify, 1);
        actual.remove(0);
        vanilla.remove(0);
        actual.put(0, Integer.valueOf(0));
        vanilla.put(0, Integer.valueOf(0));
        actual.put(113, Integer.valueOf(1270));
        vanilla.put(113, Integer.valueOf(1270));
        assertEquals(0, old.next());
        assertEquals(new java.util.ArrayList<>(vanilla.values()), new java.util.ArrayList<>(actual.values()));
        var hits = new java.util.ArrayList<Integer>();
        actual.candidates(classify, 1).forEachRemaining(value -> {
            if (classify.applyAsLong(value) == 1) hits.add(value);
        });
        assertEquals(java.util.List.of(1270, 127, 254, 381, 508, 0), hits);
    }

    @Test
    @SuppressWarnings("unchecked")
    void deserializedLookupRetainsInsertionOrderWithoutItsClassifier() throws Exception {
        var bytes = new java.io.ByteArrayOutputStream();
        try (var out = new java.io.ObjectOutputStream(bytes)) {
            out.writeObject(Int2ObjectConcurrentHashMap.<String>withClassifiedSnapshots(v -> 1L));
        }
        try (var in = new java.io.ObjectInputStream(new java.io.ByteArrayInputStream(bytes.toByteArray()))) {
            var restored = (Int2ObjectConcurrentHashMap<String>) in.readObject();
            restored.put(31, "first");
            restored.put(0, "second");
            restored.put(2, "third");
            var order = java.util.List.of("first", "second", "third");
            assertEquals(order, java.util.List.copyOf(restored.values()));
            assertEquals(order, java.util.List.copyOf(restored.clone().values()));
        }
    }

    @Test
    void classificationFollowsPageIdentityNotSizeOrKeys() {
        record Type(long bits) {}
        java.util.function.ToLongFunction<Type> classify = Type::bits;
        var map = Int2ObjectConcurrentHashMap.withClassifiedSnapshots(classify);
        for (int i = 0; i < DENSE_SIZE; i++) map.put(i, new Type(1));
        assertFalse(map.candidates(classify, 2).hasNext(), "all pages exclude this type");
        assertValueOrder(map.values().iterator(), map.candidates(v -> 2, 2));

        var match = new Type(2);
        var unknown = new Type(-1);
        map.put(1, match);
        map.put(2, unknown);
        map.put(3, null);
        var old = map.candidates(classify, 2);
        var previous = map.values().iterator();
        var replacement = new Type(2);
        map.put(1, replacement);
        var added = new Type(2);
        map.put(4, added);

        int seen = 0;
        while (previous.hasNext()) {
            var value = previous.next();
            if (value != null && value.bits() == 1) continue;
            Type candidate;
            do {
                candidate = old.next();
            } while (candidate != null && candidate.bits() == 1);
            assertSame(value, candidate);
            if (candidate == match) old.remove();
            seen++;
        }
        assertEquals(3, seen);
        while (old.hasNext()) assertEquals(1, old.next().bits());
        assertSame(replacement, map.get(1));
        var fresh = map.candidates(classify, 2);
        var found = new java.util.ArrayList<Type>();
        fresh.forEachRemaining(v -> { if (v != null && v.bits() == 2) found.add(v); });
        assertEquals(2, found.size());
        assertTrue(found.stream().anyMatch(v -> v == replacement));
        assertTrue(found.stream().anyMatch(v -> v == added));
        assertValueOrder(map.values().iterator(), map.candidates(classify, 0));
    }

    @Test
    void ownerRechecksPagesAfterHelperPrewarm() throws Exception {
        var requested = new CompletableFuture<Preparation>();
        var releaseOwner = new CountDownLatch(1);
        var actual = Int2ObjectConcurrentHashMap.<Object>withSharedSnapshots((size, stripes, prepare) -> {
            if (requested.complete(new Preparation(stripes, prepare))) {
                awaitRelease(releaseOwner);
            }
        });
        var expected = new Int2ObjectConcurrentHashMap<Object>();
        populate(expected, actual);
        Object missing = new Object();
        Object firstReplacement = new Object();
        Object secondReplacement = new Object();
        Object inserted = new Object();

        var owner = start(actual.values()::iterator);
        try {
            var preparation = requested.get(TIMEOUT_SECONDS, SECONDS);
            var helper = start(() -> {
                // This writes through every initialized stripe while the owner is in the callback.
                actual.defaultReturnValue(missing);
                for (int stripe = 0; stripe < preparation.stripes(); stripe++) {
                    preparation.prepare().accept(stripe);
                }
                mutatePreparedMap(actual, firstReplacement, secondReplacement, inserted);
                return null;
            });
            try {
                helper.get(TIMEOUT_SECONDS, SECONDS);
            } finally {
                helper.cancel(true);
            }
            expected.defaultReturnValue(missing);
            mutatePreparedMap(expected, firstReplacement, secondReplacement, inserted);
            releaseOwner.countDown();
            var captured = owner.get(TIMEOUT_SECONDS, SECONDS);

            // Fast entries belong to a detached view, not to the captured pages or the map.
            var detached = actual.int2ObjectEntrySet().fastIterator();
            var entry = detached.next();
            assertSame(expected.get(entry.getIntKey()), entry.setValue(new Object()));
            detached.remove();
            assertValueOrder(expected.values().iterator(), captured);
            assertViewsMatch(expected, actual);
        } finally {
            releaseOwner.countDown();
            owner.cancel(true);
        }
    }

    @Test
    void refusingHelperStillAllowsWarmAndNestedIteration() {
        var requests = new AtomicInteger();
        var actual = Int2ObjectConcurrentHashMap.<Object>withSharedSnapshots((size, stripes, prepare) -> {
            requests.incrementAndGet();
        });
        var expected = new Int2ObjectConcurrentHashMap<Object>();
        populate(expected, actual);
        var values = actual.values();

        var outer = values.iterator();
        var expectedOuter = expected.values().iterator();
        assertSame(expectedOuter.next(), outer.next());
        int coldRequests = requests.get();
        assertTrue(coldRequests > 0, "dense cold snapshot should offer work");
        assertValueOrder(expected.values().iterator(), values.iterator());
        assertEquals(coldRequests, requests.get(), "warm snapshot should not offer work");

        Object replacement = new Object();
        expected.replace(0, replacement);
        actual.replace(0, replacement);
        assertValueOrder(expected.values().iterator(), values.iterator());
        assertValueOrder(expectedOuter, outer);
    }

    @Test
    void retainedViewsAndIteratorsSurviveWritesTrimAndClear() {
        var actual = Int2ObjectConcurrentHashMap.<Object>withSharedSnapshots((size, stripes, prepare) -> {
            fail("small snapshots should not request helpers");
        });
        var expected = new Int2ObjectConcurrentHashMap<Object>();
        // These two nonzero keys share a stripe; trim can change its order without changing its size.
        int first = 0x1_0001;
        int second = 0x4_0004;
        putBoth(expected, actual, first, new Object());
        putBoth(expected, actual, second, new Object());
        putBoth(expected, actual, 0, null);
        putBoth(expected, actual, 1, new Object());
        var keys = actual.keySet();
        var expectedKeys = expected.keySet();
        var entries = actual.int2ObjectEntrySet();
        var expectedEntries = expected.int2ObjectEntrySet();
        var liveValues = actual.values();
        var captured = liveValues.iterator();
        var expectedCaptured = expected.values().iterator();

        // EntityLookup may put a different entity at the same numeric ID.
        Object replaced = new Object();
        expected.put(first, replaced);
        actual.put(first, replaced);
        assertValueOrder(expected.values().iterator(), liveValues.iterator());

        Object computed = new Object();
        expected.compute(1, (key, old) -> computed);
        actual.compute(1, (key, old) -> computed);
        assertValueOrder(expected.values().iterator(), liveValues.iterator());

        putBoth(expected, actual, -7, new Object());
        assertValueOrder(expected.values().iterator(), liveValues.iterator());
        assertTrue(expected.trim());
        assertTrue(actual.trim());
        assertViewsMatch(expected, actual);
        var trimmed = liveValues.iterator();
        var expectedTrimmed = expected.values().iterator();

        expected.clear();
        actual.clear();
        assertTrue(liveValues.isEmpty());
        assertValueOrder(expected.values().iterator(), liveValues.iterator());
        assertViewsMatch(expected, actual);
        putBoth(expected, actual, 0, new Object());
        assertValueOrder(expected.values().iterator(), liveValues.iterator());

        assertKeyOrder(expectedKeys, keys);
        assertFastEntryOrder(expectedEntries, entries);
        assertValueOrder(expectedCaptured, captured);
        assertValueOrder(expectedTrimmed, trimmed);
    }

    @Test
    void removalAfterCrossingPageBoundaryUsesLastReturnedKeyAndValueIdentity() {
        var actual = Int2ObjectConcurrentHashMap.<Object>withSharedSnapshots((size, stripes, prepare) -> {});
        var expected = new Int2ObjectConcurrentHashMap<Object>();
        for (int key = 0; key < 3; key++) {
            putBoth(expected, actual, key, new Token(key));
        }
        var iterator = actual.values().iterator();
        var expectedIterator = expected.values().iterator();
        assertThrows(IllegalStateException.class, iterator::remove);

        var stale = (Token) expectedIterator.next();
        assertSame(stale, iterator.next());
        expected.remove(stale.key());
        actual.remove(stale.key());
        var equalReplacement = new Token(stale.key());
        putBoth(expected, actual, stale.key(), equalReplacement);
        assertTrue(iterator.hasNext());
        expectedIterator.remove();
        iterator.remove();
        assertSame(equalReplacement, actual.get(stale.key()));
        assertThrows(IllegalStateException.class, iterator::remove);

        var restored = (Token) expectedIterator.next();
        assertSame(restored, iterator.next());
        expected.remove(restored.key());
        actual.remove(restored.key());
        putBoth(expected, actual, restored.key(), restored);
        assertTrue(iterator.hasNext());
        expectedIterator.remove();
        iterator.remove();
        assertFalse(actual.containsKey(restored.key()));
        assertValueOrder(expected.values().iterator(), actual.values().iterator());

        assertSame(expectedIterator.next(), iterator.next());
        assertFalse(iterator.hasNext());
        expectedIterator.remove();
        iterator.remove();
        assertThrows(NoSuchElementException.class, iterator::next);
        assertViewsMatch(expected, actual);
    }

    private static void populate(Int2ObjectConcurrentHashMap<Object> expected,
                                 Int2ObjectConcurrentHashMap<Object> actual) {
        for (int key = 0; key < DENSE_SIZE; key++) {
            putBoth(expected, actual, key, new Object());
        }
    }

    private static void putBoth(Int2ObjectConcurrentHashMap<Object> expected,
                                Int2ObjectConcurrentHashMap<Object> actual, int key, Object value) {
        expected.put(key, value);
        actual.put(key, value);
    }

    private static void mutatePreparedMap(Int2ObjectConcurrentHashMap<Object> map,
                                          Object first, Object second, Object inserted) {
        map.replace(1, second);
        map.replace(0, first);
        map.remove(DENSE_SIZE - 1);
        map.put(-1, inserted);
    }

    private static void assertViewsMatch(Int2ObjectConcurrentHashMap<Object> expected,
                                         Int2ObjectConcurrentHashMap<Object> actual) {
        assertEquals(expected.size(), actual.size());
        assertKeyOrder(expected.keySet(), actual.keySet());
        assertFastEntryOrder(expected.int2ObjectEntrySet(), actual.int2ObjectEntrySet());
        assertValueOrder(expected.values().iterator(), actual.values().iterator());
    }

    private static void assertKeyOrder(IntSet expected, IntSet actual) {
        var expectedKeys = expected.iterator();
        var actualKeys = actual.iterator();
        while (expectedKeys.hasNext()) {
            assertTrue(actualKeys.hasNext(), "key view ended early");
            assertEquals(expectedKeys.nextInt(), actualKeys.nextInt());
        }
        assertFalse(actualKeys.hasNext(), "key view contains extra keys");
    }

    private static void assertFastEntryOrder(Int2ObjectMap.FastEntrySet<Object> expected,
                                             Int2ObjectMap.FastEntrySet<Object> actual) {
        var expectedEntries = expected.fastIterator();
        var actualEntries = actual.fastIterator();
        while (expectedEntries.hasNext()) {
            assertTrue(actualEntries.hasNext(), "fast iterator ended early");
            var expectedEntry = expectedEntries.next();
            var actualEntry = actualEntries.next();
            assertEquals(expectedEntry.getIntKey(), actualEntry.getIntKey());
            assertSame(expectedEntry.getValue(), actualEntry.getValue());
        }
        assertFalse(actualEntries.hasNext(), "fast iterator contains extra entries");
    }

    private static void assertValueOrder(Iterator<?> expected, Iterator<?> actual) {
        while (expected.hasNext()) {
            assertTrue(actual.hasNext(), "values iterator ended early");
            assertSame(expected.next(), actual.next());
        }
        assertFalse(actual.hasNext(), "values iterator contains extra values");
    }

    private static <T> FutureTask<T> start(Callable<T> action) {
        var task = new FutureTask<>(action);
        Thread.ofVirtual().start(task);
        return task;
    }

    private static void awaitRelease(CountDownLatch release) {
        try {
            assertTrue(release.await(2 * TIMEOUT_SECONDS, SECONDS), "owner was not released");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError("owner was interrupted before release", interrupted);
        }
    }

    private record Preparation(int stripes, IntConsumer prepare) {}

    private record Token(int key) {}
}
