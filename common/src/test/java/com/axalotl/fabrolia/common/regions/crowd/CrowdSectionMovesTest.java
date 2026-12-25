package com.axalotl.fabrolia.common.regions.crowd;

import com.axalotl.fabrolia.api.utils.ConcurrentList;
import com.axalotl.fabrolia.common.regions.crowd.CrowdSectionMoves.Decorator;
import com.axalotl.fabrolia.common.regions.crowd.CrowdSectionMoves.Residency;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntityInLevelCallback;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.level.entity.Visibility;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class CrowdSectionMovesTest {
    private final CrowdSectionMoves.Stamp stamp = new CrowdSectionMoves.Stamp();
    private final ConcurrentList<Object> a = new ConcurrentList<>(), b = new ConcurrentList<>(),
            c = new ConcurrentList<>();

    @Test
    void readersNeverMissOrRepeatAConcurrentlyCrossingEntity() throws Exception {
        List<ConcurrentList<Object>> sections = List.of(a, b, c);
        var movers = new ArrayList<Thread>();
        var tokens = new ArrayList<String>();
        for (int i = 0; i < 4; i++) {
            String token = "mover" + i;
            tokens.add(token);
            sections.get(i % 3).add(token);
            movers.add(new Thread(() -> {
                int at = sections.get(0).contains(token) ? 0 : sections.get(1).contains(token) ? 1 : 2;
                for (int move = 0; move < 3_000; move++) {
                    int to = (at + 1 + ThreadLocalRandom.current().nextInt(2)) % 3;
                    cross(token, sections.get(at), sections.get(to));
                    at = to;
                    LockSupport.parkNanos(1_000);
                }
            }));
        }
        movers.forEach(Thread::start);
        var view = new CrowdSectionMoves.View();
        boolean forward = true;
        while (movers.stream().anyMatch(Thread::isAlive)) {
            view.open(stamp);
            var seen = new ArrayList<Object>();
            for (int i = 0; i < 3; i++) {
                seen.addAll(read(view, sections.get(forward ? i : 2 - i)));
                Thread.yield();
            }
            forward = !forward;
            assertEquals(4, seen.size(), () -> "walk saw " + seen);
            for (String token : tokens) assertTrue(seen.contains(token), () -> "walk saw " + seen);
        }
        for (Thread mover : movers) mover.join();
    }

    @Test
    void aWalkKeepsSeeingAMoverWhereItStartedInEitherDirection() throws Exception {
        a.add("ahead");
        b.add("behind");
        var view = new CrowdSectionMoves.View();
        view.open(stamp);
        assertEquals(List.of("ahead"), read(view, a));
        onOtherThread(() -> {
            cross("ahead", a, b); // Already read: must not show up again.
            cross("behind", b, a); // Its old section is still unread, its new one already passed.
        });
        assertEquals(List.of("behind"), read(view, b));
        view.open(stamp);
        assertEquals(List.of("behind"), read(view, a));
        assertEquals(List.of("ahead"), read(view, b));
    }

    @Test
    void anUnfinishedCrossingDoesNotHideOrDoubleItsMoverAndLaterOnesAreSeenWhereTheyLanded() throws Exception {
        a.add("slow");
        a.add("fast");
        var open = new CrowdSectionMoves.Move[1];
        onOtherThread(() -> {
            open[0] = stamp.begin("slow", a, b);
            a.remove("slow");
            cross("fast", a, c);
        });
        var view = new CrowdSectionMoves.View();
        view.open(stamp);
        assertEquals(List.of("slow"), read(view, a));
        onOtherThread(() -> {
            b.add("slow");
            stamp.end(open[0]);
        });
        assertEquals(List.of(), read(view, b));
        assertEquals(List.of("fast"), read(view, c)); // It finished before this walk began.
    }

    @Test
    void twoCrossingsDuringOneWalkLeaveTheMoverAtItsFirstSection() throws Exception {
        a.add("mover");
        var view = new CrowdSectionMoves.View();
        view.open(stamp);
        onOtherThread(() -> {
            cross("mover", a, b);
            cross("mover", b, c);
        });
        assertEquals(List.of(), read(view, c));
        assertEquals(List.of("mover"), read(view, a));
        assertEquals(List.of(), read(view, b));
    }

    @Test
    void everyBucketIsInBodyOrderAsSoonAsAMemberLands() {
        var everything = new ConcurrentList<Object>(List.of("old"));
        var villagers = new ConcurrentList<Object>(List.of("old"));
        CrowdSectionMoves.Buckets section = () -> List.of(everything, villagers);
        land(section, "second", 1); // Body 1 finished its crossing before body 0.
        land(section, "first", 0);
        assertEquals(List.of("old", "first", "second"), everything);
        assertEquals(List.of("old", "first", "second"), villagers);
        CrowdSectionMoves.finishWindow();

        // The next window starts from that order: nothing older than it moves.
        land(section, "mover", 5);
        land(section, "baby", 3); // Born behind a stop, after body 5 had crossed.
        land(section, "twin", 3);
        assertEquals(List.of("old", "first", "second", "baby", "twin", "mover"), everything);
        assertEquals(List.of("old", "first", "second", "baby", "twin", "mover"), villagers);
        everything.remove("baby");
        villagers.remove("baby");
        land(section, "baby", 6); // Came back: counts from its latest arrival.
        assertEquals(List.of("old", "first", "second", "twin", "mover", "baby"), everything);
        CrowdSectionMoves.finishWindow();
    }

    @Test
    void derivedListsAreRebuiltOnlyWhenTheOrderChanged() {
        var members = new ConcurrentList<Object>();
        var rebuilt = new AtomicInteger();
        var section = new CrowdSectionMoves.Buckets() {
            @Override public Iterable<? extends List<?>> fabrolia$buckets() { return List.of(members); }
            @Override public void fabrolia$reordered() { rebuilt.incrementAndGet(); }
        };
        land(section, "first", 0);
        land(section, "third", 2);
        assertEquals(0, rebuilt.get());
        land(section, "second", 1);
        assertEquals(1, rebuilt.get());
        CrowdSectionMoves.finishWindow();
    }

    @Test
    void aWalkerSeesEveryMemberOnceWhileArrivalsAreReordered() throws Exception {
        var members = new ArrayList<String>();
        for (int i = 0; i < 64; i++) members.add("member" + i);
        var everything = new ConcurrentList<Object>(members);
        CrowdSectionMoves.Buckets section = () -> List.of(everything);
        var writer = new Thread(() -> {
            var random = ThreadLocalRandom.current();
            for (int i = 0; i < 20_000; i++) {
                CrowdSectionMoves.logArrival(section, members.get(random.nextInt(64)), random.nextInt(64));
            }
            CrowdSectionMoves.finishWindow();
        });
        writer.start();
        while (writer.isAlive()) {
            var seen = new ArrayList<Object>();
            everything.readOnlyIterator().forEachRemaining(seen::add);
            assertEquals(64, seen.size());
            assertEquals(64, new HashSet<>(seen).size(), () -> "walk saw " + seen);
        }
        writer.join();
    }

    @Test
    void crossingNeedsAnExistingDestinationOfTheSameVisibilityAndAResidentLeftBehind() {
        var source = section(Visibility.TICKING);
        var destination = section(Visibility.TICKING);
        assertFalse(stamp.reserve(source, null, () -> 5), "missing destination");
        assertFalse(stamp.reserve(source, section(Visibility.TRACKED), () -> 5), "different visibility");
        assertFalse(stamp.reserve(source, destination, () -> 1), "source would empty");
        var residents = new AtomicInteger(3);
        assertTrue(stamp.reserve(source, destination, residents::get));
        assertTrue(stamp.reserve(source, destination, residents::get));
        assertFalse(stamp.reserve(source, destination, residents::get), "two residents are already leaving");
        stamp.release(source);
        stamp.release(source);
        residents.set(2);
        assertTrue(stamp.reserve(source, destination, residents::get));
    }

    @Test
    void aWrappedCallbackIsUsedOnlyThroughARecognisedWrapperWithoutListeners() throws Exception {
        var nativeCallback = new NativeCallback();
        var wrapper = new Wrapper(nativeCallback);
        var listeners = new ArrayList<>();
        var decorator = Decorator.of(Wrapper.class, listeners);
        assertSame(nativeCallback, CrowdSectionMoves.nativeCallback(nativeCallback));
        assertNull(CrowdSectionMoves.nativeCallback(wrapper), "unknown wrapper");
        assertSame(nativeCallback, CrowdSectionMoves.nativeCallback(wrapper, type -> decorator));
        listeners.add("registered later");
        assertNull(CrowdSectionMoves.nativeCallback(wrapper, type -> decorator), "a listener would run");
        listeners.clear();
        assertNull(CrowdSectionMoves.nativeCallback(new Wrapper(wrapper), type -> decorator), "foreign delegate");
    }

    private static final class NativeCallback implements EntityInLevelCallback, Residency {
        @Override public void onMove() {}
        @Override public void onRemove(Entity.RemovalReason reason) {}
        @Override public EntitySectionStorage<?> fabrolia$moveStorage() { return null; }
        @Override public long fabrolia$sectionKey() { return 0; }
        @Override public EntitySection<?> fabrolia$section() { return null; }
    }

    private record Wrapper(EntityInLevelCallback callback) implements EntityInLevelCallback {
        @Override public void onMove() { callback.onMove(); }
        @Override public void onRemove(Entity.RemovalReason reason) { callback.onRemove(reason); }
    }

    private static EntitySection<Entity> section(Visibility visibility) {
        return new EntitySection<>(Entity.class, visibility);
    }

    /** The native add followed by its hook. */
    @SuppressWarnings("unchecked")
    private static void land(CrowdSectionMoves.Buckets section, Object member, int body) {
        for (List<?> bucket : section.fabrolia$buckets()) ((List<Object>) bucket).add(member);
        CrowdSectionMoves.logArrival(section, member, body);
    }

    private void cross(Object token, ConcurrentList<Object> from, ConcurrentList<Object> to) {
        var move = stamp.begin(token, from, to);
        from.remove(token);
        to.add(token);
        stamp.end(move);
    }

    private static List<Object> read(CrowdSectionMoves.View view, ConcurrentList<Object> section) {
        var members = new ArrayList<Object>();
        view.see(section.readOnlyIterator(), section, null).forEachRemaining(members::add);
        return members;
    }

    private static void onOtherThread(Runnable action) throws InterruptedException {
        Thread thread = new Thread(action);
        thread.start();
        thread.join();
    }
}
