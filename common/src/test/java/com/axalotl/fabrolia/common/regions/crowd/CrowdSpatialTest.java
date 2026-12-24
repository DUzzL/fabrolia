package com.axalotl.fabrolia.common.regions.crowd;

import com.axalotl.fabrolia.api.utils.ConcurrentList;
import com.axalotl.fabrolia.api.utils.ConcurrentList.SnapshotIterator;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.stream.IntStream;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.allocate;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.set;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class CrowdSpatialTest {
    private static final AABB QUERY = new AABB(-8.30, 0, -8.30, -8.18, 1, -8.18);

    @Test
    void expandedFootprintsIncludeMovedBoxesAndUnregisteredActorsInEncounterOrder() {
        Fixture f = new Fixture();
        f.bounds[0] = f.bounds[64] = f.near;
        f.live[0] = box(-10, -10); // A conservative candidate, but no live hit.
        f.live[64] = f.live[69] = box(-9, -9);
        f.bounds[69] = null;
        f.near.observe(f.live[64]); // Full one-block move, with the largest admitted width.
        var cursor = f.cursor();
        var hits = new ArrayList<Integer>();
        var scanned = new ArrayList<Integer>();
        cursor.forEachRemaining(i -> {
            scanned.add(i);
            if (f.live[i] != null && f.live[i].intersects(QUERY)) hits.add(i);
        });
        assertEquals(List.of(0, 64, 69), scanned);
        assertEquals(List.of(64, 69), hits);
    }

    @Test
    void anEscapeInTheCallbackDoesNotReplayPastCandidatesOrMissFutureHits() {
        Fixture f = new Fixture();
        f.bounds[2] = f.bounds[64] = f.near;
        f.live[2] = f.live[64] = box(-9, -9);
        var hits = new ArrayList<Integer>();
        f.cursor().forEachRemaining(i -> {
            if (f.live[i] == null || !f.live[i].intersects(QUERY)) return;
            hits.add(i);
            if (i == 2) {
                f.move(0, box(-9, -9));
                f.move(3, box(-9, -9));
            }
        });
        assertEquals(List.of(2, 3, 64), hits);
    }

    @Test
    void anEscapeDiscardsALookedAheadCandidateOnlyOnTheAffectedPage() {
        var spatial = new CrowdSpatial();
        Fixture affected = new Fixture(spatial), independent = new Fixture(spatial);
        affected.bounds[0] = affected.bounds[64] = affected.near;
        independent.bounds[64] = independent.near;
        var cursor = affected.cursor();
        var other = independent.cursor();
        assertEquals(0, cursor.next());
        assertTrue(cursor.hasNext()); // Looks over ordinal 1 to 64.
        affected.move(1, box(-9, -9));
        assertEquals(1, cursor.next());
        assertEquals(List.of(64), drain(other));
    }

    @Test
    void anEscapeBeforeConstructionKeepsOnlyThatOrdinalAlwaysLive() {
        Fixture f = new Fixture();
        f.move(0, box(-9, -9));
        f.bounds[64] = f.near;
        assertEquals(List.of(0, 64), drain(f.cursor()));
    }

    @Test
    void anEscapeInvalidatesEveryDependentPageIncludingOneStillUnderConstruction() throws Exception {
        var spatial = new CrowdSpatial();
        Fixture published = new Fixture(spatial), building = new Fixture(spatial);
        published.bounds[0] = published.near;
        building.bounds[0] = building.near;
        building.bounds[1] = published.bounds[1];
        var existing = published.cursor();
        assertEquals(0, existing.next());

        var subscribed = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        var pin = building.pin();
        var build = new FutureTask<>(() -> CrowdSpatial.Page.build(pin, i -> {
            if ((Integer) i == 2) {
                subscribed.countDown(); // The previous ordinal has subscribed, but the page is not published.
                try {
                    assertTrue(finish.await(5, SECONDS));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                }
            }
            return building.bounds[(Integer) i];
        }));
        Thread.ofVirtual().start(build);
        try {
            assertTrue(subscribed.await(5, SECONDS));
            published.move(1, box(-9, -9));
            assertEquals(1, existing.next());
        } finally {
            finish.countDown();
        }
        var fresh = new CrowdSpatial.Cursor<>(building.list, build.get(5, SECONDS), pin, QUERY);
        assertEquals(0, fresh.next());
        assertEquals(1, fresh.next());
    }

    @Test
    void equalSizeMembershipChangeContinuesLinearlyOnThePinnedOrder() {
        Fixture f = new Fixture();
        f.bounds[0] = f.bounds[64] = f.near;
        var cursor = f.cursor();
        assertEquals(0, cursor.next());
        assertTrue(cursor.hasNext());
        f.list.remove(Integer.valueOf(1));
        f.list.add(100);
        assertEquals(IntStream.range(1, 70).boxed().toList(), drain(cursor));
        // The next vanilla traversal sees the new membership (the old page does not).
        assertEquals(IntStream.concat(IntStream.of(0), IntStream.concat(IntStream.range(2, 70), IntStream.of(100)))
                .boxed().toList(), drain(f.list.readOnlyIterator()));
    }

    @Test
    void duplicateRegistrationKeepsTheActorLiveAndNonOwningCloseCannotClearIt() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var left = new CrowdSpatial();
        var right = new CrowdSpatial();
        var shared = actor(1, -2);
        var leftNear = actor(2, -10);
        var rightNear = actor(3, -10);
        var repeated = actor(4, -2);
        var rightFar = actor(5, -2);
        Entity[] leftCut = {leftNear, shared};
        Entity[] rightCut = {rightNear, shared, repeated, repeated, rightFar};
        var leftSection = new Section(leftNear, shared);
        var rightSection = new Section(rightNear, shared, repeated, rightFar);
        try {
            left.openIndexed(leftCut, 0, leftCut.length);
            var prior = leftSection.query(left);
            assertSame(leftNear, prior.next());
            right.openIndexed(rightCut, 0, rightCut.length);
            assertSame(shared, prior.next()); // No bounds write was needed to revoke the old proof.
            assertEquals(List.of(rightNear, shared, repeated), drain(rightSection.query(right)));
            right.close();
            // The left window still owns the ambiguous registration. Reopening right
            // must not let it prune the shared actor; it can still prune rightFar.
            right.openIndexed(rightCut, 0, rightCut.length);
            assertEquals(List.of(rightNear, shared, repeated), drain(rightSection.query(right)));
        } finally {
            right.close();
            left.close();
        }
    }

    @Test
    void closingThenReopeningDoesNotReusePagesOrStrandAnOldPin() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var spatial = new CrowdSpatial();
        var first = actor(1, -10);
        var far = actor(2, -2);
        var last = actor(3, -10);
        Entity[] cut = {first, far, last};
        var section = new Section(first, far, last);
        try {
            spatial.openIndexed(cut, 0, cut.length);
            var old = section.query(spatial);
            assertSame(first, old.next());
            assertTrue(old.hasNext());
            spatial.close();

            spatial.openIndexed(cut, 0, cut.length);
            assertEquals(List.of(first, last), drain(section.query(spatial)));
            assertEquals(List.of(far, last), drain(old));
        } finally {
            spatial.close();
        }
    }

    @Test
    void aMatchingClassBucketSharesTheSectionMasksAndTheirInvalidation() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var spatial = new CrowdSpatial();
        var first = actor(1, -10);
        var far = actor(2, -2);
        var last = actor(3, -10);
        var section = new Section(first, far, last);
        var living = new ConcurrentList<>(List.of(first, far, last));
        try {
            spatial.openIndexed(new Entity[]{first, far, last}, 0, 3);
            assertEquals(List.of(first, last), drain(section.query(spatial, living)));
            assertEquals(1, spatial.maskedSections());
            var cursor = section.query(spatial, living);
            assertSame(first, cursor.next());
            far.moveBox(-10); // The section page is the only one subscribed to this actor.
            assertEquals(List.of(far, last), drain(cursor));
        } finally {
            spatial.close();
        }
    }

    @Test
    void aClassBucketInAnotherOrderBuildsItsOwnMasksOnlyAfterEnoughWalks() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var spatial = new CrowdSpatial();
        var first = actor(1, -10);
        var far = actor(2, -2);
        var last = actor(3, -10);
        var section = new Section(first, far, last);
        var living = new ConcurrentList<>(List.of(far, first, last));
        try {
            spatial.openIndexed(new Entity[]{first, far, last}, 0, 3);
            assertEquals(List.of(first, last), drain(section.query(spatial)));
            for (int i = 1; i < CrowdSpatial.BUILD_AFTER; i++) {
                assertEquals(List.of(far, first, last), drain(section.query(spatial, living)));
            }
            assertEquals(List.of(first, last), drain(section.query(spatial, living)));
        } finally {
            spatial.close();
        }
    }

    @Test
    void masksReturnAfterAMembershipChangeAndKeepTheNewcomerLive() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var spatial = new CrowdSpatial();
        var first = actor(1, -10);
        var far = actor(2, -2);
        var newcomer = actor(3, -2); // Not in this window's cut.
        var section = new Section(first, far);
        try {
            spatial.openIndexed(new Entity[]{first, far}, 0, 2);
            var before = section.query(spatial);
            assertSame(first, before.next());
            section.list.add(newcomer);
            for (int i = 1; i < CrowdSpatial.BUILD_AFTER; i++) {
                assertEquals(List.of(first, far, newcomer), drain(section.query(spatial)));
            }
            assertEquals(List.of(first, newcomer), drain(section.query(spatial)));
            assertEquals(List.of(far), drain(before)); // The old pin never borrows the new page.
            var after = section.query(spatial);
            assertSame(first, after.next());
            far.moveBox(-10);
            assertEquals(List.of(far, newcomer), drain(after));
        } finally {
            spatial.close();
        }
    }

    @Test
    void maskedHitsMatchLinearWalksThroughMovesEscapesAndMembershipChanges() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var random = new Random(8);
        var spatial = new CrowdSpatial();
        var actors = new Actor[200];
        for (int i = 0; i < actors.length; i++) actors[i] = actor(i + 1, -random.nextDouble(16));
        var section = new Section(actors);
        var living = new ConcurrentList<>(List.of(actors));
        int visited = 0, linear = 0;
        try {
            spatial.openIndexed(actors, 0, actors.length - 5);
            for (int step = 0; step < 3000; step++) {
                var actor = actors[random.nextInt(actors.length)];
                if (step % 100 == 0) {
                    if (section.list.remove(actor)) section.list.add(actor);
                    // Leave the class bucket in its old order for a while.
                    if (step % 300 == 0) living = new ConcurrentList<>(section.list);
                } else if (step % 151 == 0) {
                    actor.moveBox(-random.nextDouble(16));
                } else {
                    actor.moveBox(actor.getX() + random.nextDouble() - 0.5);
                }
                double x = -random.nextDouble(20), z = -random.nextDouble(20), size = random.nextDouble(6);
                var query = new AABB(x, 0, z, x + size, 1, z + size);
                for (var list : List.of(section.list, living)) {
                    var expected = drain(list.readOnlyIterator());
                    linear += expected.size();
                    expected.removeIf(a -> !a.getBoundingBox().intersects(query));
                    var pin = (SnapshotIterator<Actor>) list.readOnlyIterator();
                    var hits = drain(spatial.candidates(pin, list, section.list, query));
                    visited += hits.size();
                    hits.removeIf(a -> !a.getBoundingBox().intersects(query));
                    assertEquals(expected, hits, "step " + step);
                }
            }
            assertTrue(visited < linear * 3 / 4, visited + " of " + linear + " visited");
        } finally {
            spatial.close();
        }
    }

    private static <T> List<T> drain(Iterator<T> iterator) {
        var result = new ArrayList<T>();
        iterator.forEachRemaining(result::add);
        return result;
    }

    private static AABB box(double x, double z) {
        return new AABB(x - 0.75, 0, z - 0.75, x + 0.75, 1, z + 0.75);
    }

    private static Actor actor(int id, double pos) throws Exception {
        var actor = allocate(Actor.class);
        actor.setId(id);
        set(Entity.class, actor, "position", new Vec3(pos, 0, pos));
        actor.moveBox(pos);
        return actor;
    }

    private static final class Actor extends ArmorStand implements CrowdSpatial.Member {
        private volatile CrowdSpatial.Footprint footprint;

        private Actor() {
            super(null, null);
        }

        void moveBox(double pos) {
            AABB next = box(pos, pos);
            CrowdSpatial.beforeBoundsWrite(this, next);
            setBoundingBox(next);
        }

        @Override public CrowdSpatial.Footprint fabrolia$crowdFootprint() { return footprint; }
        @Override public void fabrolia$crowdFootprint(CrowdSpatial.Footprint footprint) { this.footprint = footprint; }
    }

    private static final class Section {
        final ConcurrentList<Actor> list;

        Section(Actor... actors) {
            list = new ConcurrentList<>(List.of(actors));
        }

        Iterator<Actor> query(CrowdSpatial spatial) {
            return spatial.candidates((SnapshotIterator<Actor>) list.readOnlyIterator(), list, null, QUERY);
        }

        Iterator<Actor> query(CrowdSpatial spatial, ConcurrentList<Actor> bucket) {
            return spatial.candidates((SnapshotIterator<Actor>) bucket.readOnlyIterator(), bucket, list, QUERY);
        }
    }

    private static final class Fixture {
        final ConcurrentList<Integer> list = new ConcurrentList<>(IntStream.range(0, 70).boxed().toList());
        final CrowdSpatial.Footprint near;
        final CrowdSpatial.Footprint[] bounds = new CrowdSpatial.Footprint[70];
        final AABB[] live = new AABB[70];

        Fixture() {
            this(new CrowdSpatial());
        }

        Fixture(CrowdSpatial spatial) {
            near = new CrowdSpatial.Footprint(spatial, -10, -10);
            Arrays.setAll(bounds, i -> new CrowdSpatial.Footprint(spatial, -2, -2));
        }

        void move(int i, AABB next) {
            bounds[i].observe(next);
            live[i] = next;
        }

        SnapshotIterator<Integer> pin() {
            return (SnapshotIterator<Integer>) list.readOnlyIterator();
        }

        CrowdSpatial.Cursor<Integer> cursor() {
            var pin = pin();
            var page = CrowdSpatial.Page.build(pin, i -> bounds[(Integer) i]);
            return new CrowdSpatial.Cursor<>(list, page, pin, QUERY);
        }
    }
}
