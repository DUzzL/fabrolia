package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.testsupport.TestSources;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.function.BooleanSupplier;

import static com.axalotl.fabrolia.common.testsupport.TestSources.fabroliaSource;
import static com.axalotl.fabrolia.common.testsupport.TestSources.section;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@link RemoteLinks}: islands whose storage a mod connects never tick at the same time. */
class RemoteLinksTest {

    /** A place whose island the test sets. Compared by identity, like a cell by its key. */
    private static final class Place implements RemoteLinks.End {
        volatile IslandRegistry.PIsland island;

        Place(IslandRegistry.PIsland island) {
            this.island = island;
        }

        @Override
        public IslandRegistry.PIsland owner() {
            return island;
        }
    }

    private final IslandRegistry.PIsland a = new IslandRegistry.PIsland(1, 100);
    private final IslandRegistry.PIsland b = new IslandRegistry.PIsland(2, 100);
    private final IslandRegistry.PIsland c = new IslandRegistry.PIsland(3, 100);
    private final IslandRegistry.PIsland d = new IslandRegistry.PIsland(4, 100);
    private final Place inA = new Place(a);
    private final Place inB = new Place(b);
    private final Place inC = new Place(c);

    @BeforeEach
    @AfterEach
    void clear() {
        RemoteLinks.clear();
    }

    /** What {@code CopperIslandClaims.trySource} does for a unit. */
    private static boolean startUnit(IslandRegistry.PIsland island) {
        if (!island.tryClaimAutonomousWork()) return false;
        if (RemoteLinks.admitsUnit(island)) {
            island.domain.unitGameTime = island.logicalTick + 1;
            return true;
        }
        island.unitClaim.set(false);
        return false;
    }

    private static void endUnit(IslandRegistry.PIsland island) {
        island.logicalTick++;
        RemoteLinks.releaseUnit(island, true);
    }

    @Test
    void islandsWithoutALinkTickTogether() {
        assertTrue(startUnit(a) && startUnit(b));
        assertFalse(RemoteLinks.excludes(a, b));
        assertFalse(RemoteLinks.linked(a));
    }

    @Test
    void linkedIslandsTickOneAfterTheOther() {
        RemoteLinks.link(inA, inB);
        assertTrue(RemoteLinks.linked(a) && RemoteLinks.linked(b));
        assertFalse(RemoteLinks.linked(d));
        assertTrue(startUnit(a));
        assertTrue(RemoteLinks.excludes(a, b), "the storage of b may be used in this unit");
        assertFalse(startUnit(b));
        assertFalse(b.unitClaim.get(), "a refused unit owns nothing");
        assertTrue(startUnit(d), "an island without a link is not held up");
        endUnit(a);
        assertTrue(startUnit(b));
        assertFalse(startUnit(a), "the link holds in both directions");
        endUnit(b);
        assertTrue(startUnit(a));
    }

    @Test
    void anIslandLinkedOverAnotherOneIsExcludedToo() {
        RemoteLinks.link(inA, inB);
        RemoteLinks.link(new Place(c), inB);
        assertTrue(startUnit(a));
        assertTrue(RemoteLinks.excludes(a, c));
        assertFalse(startUnit(c), "both work on the storage of b");
    }

    @Test
    void aNewLinkCountsFromTheNextUnitOn() {
        assertTrue(startUnit(a) && startUnit(b));
        RemoteLinks.link(inA, inB);
        assertFalse(RemoteLinks.excludes(a, b), "b runs right now");
        endUnit(a);
        assertFalse(startUnit(a));
        endUnit(b);
        assertTrue(startUnit(a));
        assertTrue(RemoteLinks.excludes(a, b));
    }

    @Test
    void aLinkFollowsItsPlaces() {
        RemoteLinks.link(inA, inB);
        inB.island = c; // the islands were rebuilt
        assertTrue(startUnit(a));
        assertTrue(startUnit(b));
        assertFalse(startUnit(c));
        endUnit(a);
        endUnit(b);
        inB.island = a; // they merged
        assertTrue(startUnit(a) && startUnit(c));
        endUnit(a);
        inB.island = null; // the storage was unloaded
        assertTrue(startUnit(a));
    }

    @Test
    void aLinkEndsWhenTheUsingIslandNoLongerUsesIt() {
        RemoteLinks.link(inA, inB);
        for (int i = 0; i < 3 * RemoteLinks.KEEP_UNITS; i++) {
            assertTrue(startUnit(b));
            endUnit(b);
        }
        assertEquals(1, RemoteLinks.count(), "units of the other island do not count");
        for (int i = 0; i < 3 * RemoteLinks.KEEP_UNITS; i++) {
            if (i % 20 == 0) RemoteLinks.link(inA, inB); // used again: the same link
            assertTrue(startUnit(a));
            endUnit(a);
        }
        assertEquals(1, RemoteLinks.count());
        for (int i = 0; i <= RemoteLinks.KEEP_UNITS + 20; i++) {
            assertTrue(startUnit(a));
            endUnit(a);
        }
        assertEquals(0, RemoteLinks.count());
        assertTrue(startUnit(a) && startUnit(b));
        assertFalse(RemoteLinks.excludes(a, b));
    }

    @Test
    void aLinkCannotExpireWhileTheAdmittedUnitCanRenewIt() {
        RemoteLinks.link(inA, inB);
        enterExpiringUnit();

        boolean bRunning = startUnit(b);
        RemoteLinks.link(inA, inB);
        assertTrue(RemoteLinks.excludes(a, b), "A was admitted to use B's storage");
        assertFalse(bRunning, "B cannot start while A is admitted to use its storage");
        endUnit(a);
        assertEquals(1, RemoteLinks.count(), "renewing the link keeps it for the next unit");
    }

    @Test
    void releaseRetiresTheLinkAndWakesOnlyThatUnitsLightWaiters() throws Exception {
        RemoteLinks.link(inA, inB);
        enterExpiringUnit();
        var first = a.afterTick.whenOver(a.unitClaim);
        assertFalse(startUnit(b));
        endUnit(a);

        assertTrue(startUnit(a) && startUnit(b), "the old link must be gone");
        var next = a.afterTick.whenOver(a.unitClaim);
        first.get(5, TimeUnit.SECONDS);
        assertFalse(next.isDone(), "the next tick still owns the chunk");
        endUnit(a);
        next.get(5, TimeUnit.SECONDS);
        endUnit(b);
    }

    @Test
    void anExpiringLinkStillExcludesTransitivePartnersUntilRelease() {
        RemoteLinks.link(inA, inB);
        RemoteLinks.link(inC, inB);
        enterExpiringUnit();

        assertTrue(RemoteLinks.excludes(a, c), "A and C can both work on B's storage");
        assertFalse(startUnit(c), "the transitive partner cannot start before A releases");
        endUnit(a);
        assertEquals(1, RemoteLinks.count(), "the unused link is retired at release");

        assertTrue(startUnit(a) && startUnit(c));
        RemoteLinks.link(inA, inB);
        assertFalse(RemoteLinks.excludes(a, b), "a new link cannot use the expired admission");
        assertFalse(RemoteLinks.excludes(a, c));
    }

    @Test
    void unrelatedLinksCanChangeOnEveryAdmissionWithoutHoldingUpAFreePair() {
        RemoteLinks.link(inA, inB);
        int admitted = 0;
        var inD = new Place(d);
        for (int i = 0; i < 12; i++) {
            boolean expire = i % 2 == 1;
            if (expire) {
                for (int idle = 0; idle < RemoteLinks.KEEP_UNITS; idle++) {
                    assertTrue(startUnit(c));
                    endUnit(c);
                }
                assertTrue(startUnit(c));
            }
            assertTrue(a.tryClaimAutonomousWork());
            if (RemoteLinks.admits(a, true, partner -> {
                if (expire) endUnit(c);
                else RemoteLinks.link(inC, inD);
                return false;
            })) admitted++;
            a.unitClaim.set(false);
        }
        assertEquals(12, admitted, "C and D cannot starve A");
    }

    @Test
    void validationKeepsTheWaitingIslandsPlaceWhenItsComponentChanges() {
        RemoteLinks.link(inA, inB);
        assertTrue(startUnit(b));
        assertFalse(startUnit(a));
        endUnit(b);
        long since = a.linkWaitSince;
        assertTrue(a.tryClaimAutonomousWork());
        assertFalse(RemoteLinks.admits(a, true, partner -> {
            RemoteLinks.link(inC, inB);
            return false;
        }), "C was not among the partners checked");
        a.unitClaim.set(false);
        assertEquals(since, a.linkWaitSince, "only a successful admission ends the wait");
        assertTrue(startUnit(a));
        assertTrue(RemoteLinks.excludes(a, c));
        assertEquals(0L, a.linkWaitSince);
        endUnit(a);
    }

    @Test
    void aReplacementLinkToTheSameIslandCannotReuseAClaimCheck() {
        RemoteLinks.link(inA, inB);
        RemoteLinks.link(inC, inB);
        enterExpiringUnit();
        assertTrue(b.tryClaimAutonomousWork());
        assertFalse(RemoteLinks.admits(b, false, partner -> {
            if (partner == a) endUnit(a);
            if (partner == c) {
                assertTrue(startUnit(a));
                RemoteLinks.link(inA, inB);
            }
            return false;
        }), "A restarted while detached, after B had checked its claim");
        b.unitClaim.set(false);
        endUnit(a);
    }

    @Test
    void admissionCannotAuthorizeAccessFromAnExpiredPartnerSnapshot() {
        var release = new java.util.concurrent.atomic.AtomicBoolean();
        RemoteLinks.link(inA, () -> {
            // A finishes between B's partner lookup and its claim check.
            if (release.getAndSet(false)) endUnit(a);
            return b;
        });
        enterExpiringUnit();
        release.set(true);
        boolean bAdmitted = startUnit(b);
        assertEquals(0, RemoteLinks.count());
        assertTrue(startUnit(a));
        RemoteLinks.link(inB, inA);
        assertFalse(bAdmitted && RemoteLinks.excludes(b, a),
                "the retired snapshot must not authorize B to use actively ticking A");
    }

    private void enterExpiringUnit() {
        for (int i = 0; i < RemoteLinks.KEEP_UNITS; i++) {
            assertTrue(startUnit(a));
            endUnit(a);
        }
        assertTrue(startUnit(a));
    }

    @Test
    void aReturningUserCannotLoseItsLinkToAnOldOrphanObservation() {
        class Cell implements RemoteLinks.End {
            boolean rebind;
            @Override public IslandRegistry.PIsland owner() {
                if (!rebind) return inA.island;
                rebind = false;
                inA.island = a;
                assertTrue(startUnit(a));
                return null; // D observed the old topology before A was admitted.
            }
        }
        var cell = new Cell();
        RemoteLinks.link(cell, inB);
        inA.island = null;
        for (int i = 0; i < RemoteLinks.KEEP_UNITS; i++) {
            assertTrue(startUnit(d));
            endUnit(d);
        }
        assertTrue(startUnit(d));
        cell.rebind = true;
        endUnit(d);
        assertTrue(RemoteLinks.excludes(a, b));
        assertFalse(startUnit(b), "D must not retire A's active link");
    }

    @Test
    void claimingAgainCannotReviveThePreviousUnitsGrant() {
        RemoteLinks.link(inA, inB);
        assertTrue(startUnit(a));
        endUnit(a);
        assertTrue(startUnit(b));
        assertTrue(a.tryClaimAutonomousWork());
        assertFalse(RemoteLinks.admitsUnit(a));
        assertFalse(RemoteLinks.excludes(a, b), "only an admitted unit can use storage");
        a.unitClaim.set(false);
        endUnit(b);
    }

    @Test
    void theUnitThatUsedStorageIsNotAnIdleUnit() {
        RemoteLinks.link(inA, inB);
        assertTrue(startUnit(a));
        RemoteLinks.link(inA, inB);
        endUnit(a);
        enterExpiringUnit();
        assertFalse(startUnit(b));
        endUnit(a);
        assertTrue(startUnit(b));
    }

    @Test
    void aHoldCannotRetireAnUnusedLink() {
        RemoteLinks.link(inA, inB);
        enterExpiringUnit();
        RemoteLinks.releaseUnit(a, false);
        assertTrue(startUnit(a));
        assertFalse(startUnit(b));
        endUnit(a);
        assertTrue(startUnit(b));
    }

    @Test
    void aLinkOfAPlaceThatIsGoneEndsToo() {
        RemoteLinks.link(inA, inB);
        inA.island = null;
        for (int i = 0; i <= RemoteLinks.KEEP_UNITS; i++) {
            assertTrue(startUnit(d));
            endUnit(d);
        }
        assertEquals(0, RemoteLinks.count());
    }

    @Test
    void theIslandThatWaitedGoesNext() throws Exception {
        RemoteLinks.link(inA, inB);
        assertTrue(startUnit(a));
        assertFalse(startUnit(b));
        endUnit(a);
        assertFalse(startUnit(a), "a is behind its schedule and would never let b start");
        assertTrue(startUnit(b));
        endUnit(b);
        assertTrue(startUnit(a), "b does not wait any more");
        // An island that gave up keeps nobody waiting.
        assertFalse(startUnit(b));
        endUnit(a);
        Thread.sleep(20);
        assertTrue(startUnit(a));
    }

    @Test
    void aBodyThatDoesNotTryAgainKeepsNoPlaceInTheLine() {
        RemoteLinks.link(inA, inB);
        assertTrue(startUnit(a));
        assertFalse(RemoteLinks.admits(b, false, own -> false));
        endUnit(a);
        assertTrue(startUnit(a));
    }

    @Test
    void theCallersOwnClaimsDoNotRefuseIt() {
        RemoteLinks.link(inA, inB);
        assertTrue(startUnit(a));
        assertTrue(b.tryClaimAutonomousWork());
        assertFalse(RemoteLinks.admits(b, false, own -> false));
        assertTrue(RemoteLinks.admits(b, false, own -> own == a));
    }

    @Test
    void aSaveWaitsForALinkedIsland() {
        RemoteLinks.link(inA, inB);
        assertTrue(startUnit(a));
        assertFalse(b.tryClaimToSave(), "a moves items in and out of the chests it would write");
        assertFalse(b.unitClaim.get());
        endUnit(a);
        assertTrue(b.tryClaimToSave());
    }

    /** Real threads: never two linked islands at once, and everyone gets its turn. */
    @Test
    void linkedIslandsNeverOverlapUnderLoad() throws Exception {
        RemoteLinks.link(inA, inB);
        RemoteLinks.link(inC, inB);
        IslandRegistry.PIsland[] islands = {a, b, c};
        AtomicInteger running = new AtomicInteger();
        AtomicInteger overlaps = new AtomicInteger();
        AtomicIntegerArray units = new AtomicIntegerArray(islands.length);
        long start = System.nanoTime();
        // A busy machine may not run one of the threads at all for so long.
        BooleanSupplier goesOn = () -> {
            long nanos = System.nanoTime() - start;
            return nanos < 300_000_000L
                    || nanos < 20_000_000_000L && (units.get(0) <= 10 || units.get(1) <= 10 || units.get(2) <= 10);
        };
        List<FutureTask<Void>> tasks = new ArrayList<>();
        for (int i = 0; i < islands.length; i++) {
            int index = i;
            Place user = index == 0 ? inA : index == 2 ? inC : null;
            FutureTask<Void> task = new FutureTask<>(() -> {
                while (goesOn.getAsBoolean()) {
                    if (!startUnit(islands[index])) {
                        Thread.onSpinWait();
                        continue;
                    }
                    if (user != null) RemoteLinks.link(user, inB);
                    if (running.incrementAndGet() != 1) overlaps.incrementAndGet();
                    for (int spin = 0; spin < 200; spin++) Thread.onSpinWait();
                    running.decrementAndGet();
                    units.incrementAndGet(index);
                    endUnit(islands[index]);
                }
            }, null);
            tasks.add(task);
            Thread.ofPlatform().daemon().start(task);
        }
        for (FutureTask<Void> task : tasks) task.get(30, TimeUnit.SECONDS);
        assertEquals(0, overlaps.get());
        for (int i = 0; i < islands.length; i++) {
            assertTrue(units.get(i) > 10, "island " + i + " starved: " + units);
        }
    }

    @Test
    void everyClaimOnStorageAsksForTheLinks() throws Exception {
        String copper = fabroliaSource("common/regions/CopperIslandClaims.java");
        assertTrue(section(copper, "private static boolean trySource(", "\n    }\n")
                .contains("admitted = RemoteLinks.admitsUnit(source);"), "units");
        assertTrue(section(copper, "@Override public boolean test(", "owners.add(owner);")
                .contains("if (!RemoteLinks.admits(owner, false, own -> own == source || owners.contains(own))) {"),
                "golem windows: the source's claim has no holder yet, so it is named here");
        String commands = fabroliaSource("common/regions/IslandCommands.java");
        assertTrue(section(commands,
                "static boolean mainClaim(IslandRegistry.PIsland owner, String site, LockCircle.Watch locks) {", "\n    }\n")
                .contains("while (claimWithLinked(owner, true, false) != null) {"));
        assertTrue(section(commands, "static boolean tryMainClaim(IslandRegistry.PIsland owner, String site,",
                "\n    }\n").contains("claimWithLinked(owner, false,"));
        String claim = section(commands, "private static IslandRegistry.PIsland claimWithLinked(", "\n    }\n");
        assertTrue(claim.contains("other -> mainHolds(other) || mainFenceOwns(other)"),
                "Main may ask inside a fence it is still taking, and would wait for itself");
        assertTrue(claim.contains("if (!admitted) owner.releaseClaim();"));
        assertTrue(fabroliaSource("common/mixin/server/ChunkMapMixin.java").contains("if (!owner.tryClaimToSave()) {"));
        assertTrue(fabroliaSource("common/regions/RegionScheduler.java").contains("RemoteLinks.clear();"),
                "a link names levels of the session that ended");
        assertTrue(TestSources.fabroliaSource("common/mixin/world/LevelMixin.java")
                .contains("RemoteLinks.onBlockEntityWrite((Level) (Object) this, pos);"));
    }
}
