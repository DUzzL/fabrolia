package com.axalotl.fabrolia.common.regions;

import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.field;

/**
 * FIX11 26.4 (18.14 items 5 and 6 of c5): executing tests of the listener ticks Main's connection tick
 * left to a player's island. They run the real methods of {@link AsyncIslandPlayerTicks} on a real
 * {@code PlayerState} and session (reflection for the private ones), on the test thread, which is not
 * a region worker: the thread Main's calls run on.
 *
 * <ul>
 * <li>a noted skip is appended behind the player's Main entity body of the same tick, on the append
 * paths a (owed handoff), c (in the handoff), d (handoff publication), e (deferred fallback) and f
 * (the handoff closer), each through the method that holds that call site;
 * <li>the ledger of the kept listener ticks ({@code PlayerState.lateSkips}): a kept tick is recovered by
 * a later entity body of its tick, counted as run by the island, as lost, or stays open; arms equal
 * resolutions plus the open ones.
 * </ul>
 */
class ListenerSkipExecutionTest {
    private static final long T = 100L;

    private sun.misc.Unsafe unsafe;
    private AsyncIslandPlayerTicks.PlayerState state;
    private ServerPlayer player;
    private ServerGamePacketListenerImpl listener;
    private IslandRegistry.PIsland island;
    private IslandPlayerTurnSession.OwnerStamp owner;
    private final Runnable body = () -> { };

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @BeforeEach
    void setUp() throws Exception {
        unsafe = (sun.misc.Unsafe) field(sun.misc.Unsafe.class, "theUnsafe").get(null);
        state = new AsyncIslandPlayerTicks.PlayerState();
        player = (ServerPlayer) unsafe.allocateInstance(ServerPlayer.class);
        listener = (ServerGamePacketListenerImpl) unsafe.allocateInstance(ServerGamePacketListenerImpl.class);
        listener.player = player;
        player.connection = listener;
        island = new IslandRegistry.PIsland(911L, 0L);
        owner = new IslandPlayerTurnSession.OwnerStamp(player, listener, island, island.id, island.gen,
                new EpochDomain(), 0L, 1L, IslandPlayerTurnSession.PlayerKind.REAL);
        MainClock.publishForTest(T, 0L, 50_000_000L);
        assertTrue(OrderIds.islandsOnMainClock(), "the test needs Main's clock");
        assertEquals(-1L, IslandClock.contextTime(), "the test thread is no island unit (Main's case)");
    }

    @AfterEach
    void tearDown() {
        MainClock.resetForTest();
    }

    // ---- the defect the port fixed: on Main the append never matched its tick -------------------------

    @Test
    void aNotedSkipIsAppendedBehindAnEntityBodyMainQueues() throws Exception {
        assertTrue(state.session.attach(owner));
        noteSkip();
        long recovered = AsyncIslandPlayerTicks.SKIP_RECOVERED.sum();
        long path = AsyncIslandPlayerTicks.APPENDS_BY_PATH.get(AsyncIslandPlayerTicks.APPEND_FALLBACK_MARKER);
        state.mainIngressScheduled = true; // a Main ingress task is queued already
        synchronized (state) {
            call("appendSkippedListenerLocked", new Class<?>[]{AsyncIslandPlayerTicks.PlayerState.class,
                    ServerGamePacketListenerImpl.class, int.class}, state, listener,
                    AsyncIslandPlayerTicks.APPEND_FALLBACK_MARKER);
        }
        assertEquals(List.of(body), listenerTicks(), "the listener tick of T is queued");
        assertEquals(recovered + 1, AsyncIslandPlayerTicks.SKIP_RECOVERED.sum());
        assertEquals(path + 1,
                AsyncIslandPlayerTicks.APPENDS_BY_PATH.get(AsyncIslandPlayerTicks.APPEND_FALLBACK_MARKER));
        assertEquals(Long.MIN_VALUE, state.connSkippedL, "the note is consumed");
    }

    @Test
    void anEntityBodyMainQueuesRecordsMainsTick() throws Exception {
        state.mainIngressScheduled = true;
        state.fallbackEntityAfterHandoff = true;
        synchronized (state) {
            call("convertDeferredFallbackToMarkerLocked", new Class<?>[]{AsyncIslandPlayerTicks.PlayerState.class,
                    ServerGamePacketListenerImpl.class}, state, listener);
        }
        assertEquals(T, state.lastEntityOrdinalL, "c5 recorded -1 here");
    }

    // ---- the append paths, through the methods that hold their call sites ------------------------------

    @Test
    void pathA_anOwedHandoffQueuesTheSkippedListenerTickBehindItsEntityBody() throws Exception {
        assertTrue(state.session.attach(owner));
        var handoff = state.session.prepareMainHandoff(owner).orElseThrow();
        assertTrue(state.session.acceptMainHandoff(handoff));
        assertEquals(IslandPlayerTurnSession.Phase.MAIN_HANDOFF, state.session.view().phase());
        noteSkip();
        long path = AsyncIslandPlayerTicks.APPENDS_BY_PATH.get(AsyncIslandPlayerTicks.APPEND_OWED_HANDOFF);
        synchronized (state) {
            call("oweHandoffTickLocked", new Class<?>[]{AsyncIslandPlayerTicks.PlayerState.class,
                    ServerPlayer.class}, state, player);
        }
        assertEntityBodyThenListenerTick();
        assertEquals(path + 1, AsyncIslandPlayerTicks.APPENDS_BY_PATH.get(AsyncIslandPlayerTicks.APPEND_OWED_HANDOFF));
        assertEquals(T, state.owedHandoffEntityL);
        assertEquals(T, state.owedHandoffListenerL);
        assertEquals(T, state.handoffQueuedL, "Main lands the handoff at its post-tick boundary of T");
    }

    @Test
    void theGlobalPassDoesNotDuplicateTheEntityBodyAlreadyOwedByAHandoff() throws Exception {
        try (AsyncFixture f = new AsyncFixture()) {
            assertTrue(f.state.session.attach(f.owner));
            assertTrue(f.state.session.beginMainHandoff(f.owner).isPresent());
            f.noteSkip();
            synchronized (f.state) {
                call("oweHandoffTickLocked", new Class<?>[]{
                        AsyncIslandPlayerTicks.PlayerState.class, ServerPlayer.class}, f.state, f.player);
            }

            assertTrue(AsyncIslandPlayerTicks.deferGlobalPassPlayerTick(f.player));
            f.assertEntityBodyThenListenerTick();
            assertEquals(2, f.state.mainIngress.size(), "there is one entity body and one listener tick of T");
        }
    }

    @Test
    void pathE_aDeferredFallbackQueuesTheSkippedListenerTickBehindItsEntityBody() throws Exception {
        assertTrue(state.session.attach(owner));
        noteSkip();
        state.mainIngressScheduled = true;
        state.fallbackEntityAfterHandoff = true;
        long path = AsyncIslandPlayerTicks.APPENDS_BY_PATH.get(AsyncIslandPlayerTicks.APPEND_DEFERRED_FALLBACK);
        synchronized (state) {
            call("convertDeferredFallbackToMarkerLocked", new Class<?>[]{AsyncIslandPlayerTicks.PlayerState.class,
                    ServerGamePacketListenerImpl.class}, state, listener);
        }
        assertEntityBodyThenListenerTick();
        assertEquals(path + 1,
                AsyncIslandPlayerTicks.APPENDS_BY_PATH.get(AsyncIslandPlayerTicks.APPEND_DEFERRED_FALLBACK));
    }

    @Test
    void pathC_aFallbackInTheHandoffQueuesTheSkippedListenerTickBehindItsEntityBody() throws Exception {
        try (AsyncFixture f = new AsyncFixture()) {
            assertTrue(f.state.session.attach(f.owner));
            var handoff = f.state.session.prepareMainHandoff(f.owner).orElseThrow();
            assertTrue(f.state.session.acceptMainHandoff(handoff));
            f.noteSkip();
            long path = AsyncIslandPlayerTicks.APPENDS_BY_PATH.get(AsyncIslandPlayerTicks.APPEND_IN_HANDOFF);
            assertTrue(f.markMainFallback());
            f.assertEntityBodyThenListenerTick();
            assertEquals(path + 1, AsyncIslandPlayerTicks.APPENDS_BY_PATH.get(AsyncIslandPlayerTicks.APPEND_IN_HANDOFF));
            assertEquals(T, f.state.handoffQueuedL);
        }
    }

    @Test
    void pathD_aFallbackThatPublishesTheHandoffQueuesTheSkippedListenerTickBehindItsEntityBody() throws Exception {
        try (AsyncFixture f = new AsyncFixture()) {
            assertTrue(f.state.session.attach(f.owner));
            assertEquals(IslandPlayerTurnSession.Phase.ISLAND_READY, f.state.session.view().phase());
            f.noteSkip();
            long path = AsyncIslandPlayerTicks.APPENDS_BY_PATH.get(AsyncIslandPlayerTicks.APPEND_HANDOFF_PUBLICATION);
            f.markMainFallbackTolerantOfPublication();
            f.assertEntityBodyThenListenerTick();
            assertEquals(path + 1,
                    AsyncIslandPlayerTicks.APPENDS_BY_PATH.get(AsyncIslandPlayerTicks.APPEND_HANDOFF_PUBLICATION));
        }
    }

    @Test
    void pathF_theHandoffCloserQueuesTheSkippedListenerTickBehindItsEntityBody() throws Exception {
        try (AsyncFixture f = new AsyncFixture()) {
            assertTrue(f.state.session.attach(f.owner));
            var handoff = f.state.session.prepareMainHandoff(f.owner).orElseThrow();
            assertTrue(f.state.session.acceptMainHandoff(handoff));
            f.noteSkip();
            long path = AsyncIslandPlayerTicks.APPENDS_BY_PATH.get(AsyncIslandPlayerTicks.APPEND_FALLBACK_MARKER);
            // The closer of the handoff publishes MAIN and converts the owed entity body into its
            // ordinal marker. A Main ingress task is already queued (this fixture has no server to
            // schedule one), so the closer does not arm another.
            f.state.mainIngressScheduled = true;
            Method finish = AsyncIslandPlayerTicks.class.getDeclaredMethod("finishMainHandoff",
                    AsyncIslandPlayerTicks.PlayerState.class, ServerPlayer.class,
                    IslandPlayerTurnSession.MainHandoff.class, boolean.class);
            finish.setAccessible(true);
            try {
                finish.invoke(null, f.state, f.player, handoff, true);
            } catch (InvocationTargetException e) {
                throw new AssertionError("the closer failed", e.getCause());
            }
            assertEquals(IslandPlayerTurnSession.Phase.MAIN, f.state.session.view().phase());
            f.assertEntityBodyThenListenerTick();
            assertEquals(path + 1,
                    AsyncIslandPlayerTicks.APPENDS_BY_PATH.get(AsyncIslandPlayerTicks.APPEND_FALLBACK_MARKER));
        }
    }

    // ---- the venue decision (owner question 12) ------------------------------------------------------

    @Test
    void theVenueRunsTheListenerTickOnMainWhenMainRanTheEntityBodyOfTheTick() throws Exception {
        // The island refused the new player and queued its entity body of T on Main; Main ran it at its
        // connection edge (the ordinal is consumed), before this listener tick.
        state.lastEntityOrdinalL = T;
        long ran0 = AsyncIslandPlayerTicks.VENUE_MAIN_BODY_LISTENERS.sum();
        long skips0 = AsyncIslandPlayerTicks.VENUE_LISTENER_SKIPS.sum();
        assertEquals(false, venueSkip(state), "Main runs the listener tick of T now, behind its entity body");
        assertEquals(ran0 + 1, AsyncIslandPlayerTicks.VENUE_MAIN_BODY_LISTENERS.sum());
        assertEquals(skips0, AsyncIslandPlayerTicks.VENUE_LISTENER_SKIPS.sum());
        assertEquals(Long.MIN_VALUE, state.connSkippedL, "nothing is left to the island");
        assertTrue(state.mainIngress.isEmpty());
    }

    @Test
    void theVenueLeavesTheListenerTickToTheIslandOtherwise() throws Exception {
        long skips0 = AsyncIslandPlayerTicks.VENUE_LISTENER_SKIPS.sum();
        long ran0 = AsyncIslandPlayerTicks.VENUE_MAIN_BODY_LISTENERS.sum();

        // No Main entity body of T: the island is to admit the player and run its turn (noted).
        state.lastEntityOrdinalL = T - 1;
        assertEquals(true, venueSkip(state));
        assertEquals(T, state.connSkippedL, "noted for the island's turn or its Main fallback body");
        assertEquals(skips0 + 1, AsyncIslandPlayerTicks.VENUE_LISTENER_SKIPS.sum());

        // The island already ran the player's turn of T: nothing to note.
        AsyncIslandPlayerTicks.PlayerState ran = new AsyncIslandPlayerTicks.PlayerState();
        ran.lastIslandTurnL = T;
        ran.lastEntityOrdinalL = T;
        assertEquals(true, venueSkip(ran));
        assertEquals(Long.MIN_VALUE, ran.connSkippedL);

        // Off Main's clock (islands on the wall clock) the c5 behaviour is kept.
        AsyncIslandPlayerTicks.PlayerState offClock = new AsyncIslandPlayerTicks.PlayerState();
        offClock.lastEntityOrdinalL = T;
        MainClock.resetForTest();
        try {
            assertEquals(true, venueSkip(offClock));
        } finally {
            MainClock.publishForTest(T, 0L, 50_000_000L);
        }
        assertEquals(ran0, AsyncIslandPlayerTicks.VENUE_MAIN_BODY_LISTENERS.sum(), "no Main run in these cases");
    }

    @Test
    void theCutSkipQueuesTheListenerTickOnMainWhenMainHasTheEntityBodyOfTheTick() throws Exception {
        // The cut (a Main ingress task is armed) left the turn to the island, but Main already ran the
        // player's entity body of T: the island cannot run the turn of T.
        state.mainIngressScheduled = true;
        state.lastEntityOrdinalL = T;
        long queued0 = AsyncIslandPlayerTicks.CUT_MAIN_BODY_LISTENERS.sum();
        long skips0 = AsyncIslandPlayerTicks.CUT_LISTENER_SKIPS.sum();
        assertTrue(cutSkip(state), "queued on Main");
        assertEquals(List.of(body), listenerTicks(), "the listener tick of T is in Main's ingress");
        assertEquals(queued0 + 1, AsyncIslandPlayerTicks.CUT_MAIN_BODY_LISTENERS.sum());
        assertEquals(skips0, AsyncIslandPlayerTicks.CUT_LISTENER_SKIPS.sum());
        assertEquals(Long.MIN_VALUE, state.connSkippedL, "nothing is left to the island");
    }

    @Test
    void theCutSkipLeavesTheListenerTickToTheIslandOtherwise() throws Exception {
        long skips0 = AsyncIslandPlayerTicks.CUT_LISTENER_SKIPS.sum();
        long queued0 = AsyncIslandPlayerTicks.CUT_MAIN_BODY_LISTENERS.sum();
        state.mainIngressScheduled = true;
        state.lastEntityOrdinalL = T - 1;
        assertEquals(false, cutSkip(state));
        assertEquals(T, state.connSkippedL, "noted for the island's turn or its Main fallback body");
        assertEquals(skips0 + 1, AsyncIslandPlayerTicks.CUT_LISTENER_SKIPS.sum());
        assertTrue(state.mainIngress.isEmpty());

        // A disconnect is pending: the c5 note, no listener tick queued for a leaving player.
        AsyncIslandPlayerTicks.PlayerState leaving = new AsyncIslandPlayerTicks.PlayerState();
        leaving.mainIngressScheduled = true;
        leaving.mainDisconnectPending = true;
        leaving.lastEntityOrdinalL = T;
        assertEquals(false, cutSkip(leaving));
        assertTrue(leaving.mainIngress.isEmpty());

        // The island already ran the player's turn of T: neither noted nor queued.
        AsyncIslandPlayerTicks.PlayerState ran = new AsyncIslandPlayerTicks.PlayerState();
        ran.lastIslandTurnL = T;
        ran.lastEntityOrdinalL = T;
        assertEquals(false, cutSkip(ran));
        assertEquals(Long.MIN_VALUE, ran.connSkippedL);
        assertTrue(ran.mainIngress.isEmpty());
        assertEquals(queued0, AsyncIslandPlayerTicks.CUT_MAIN_BODY_LISTENERS.sum());
    }

    private boolean cutSkip(AsyncIslandPlayerTicks.PlayerState s) {
        synchronized (s) {
            return AsyncIslandPlayerTicks.cutListenerSkipLocked(s, listener, body, IslandPlayerTurnSession.Phase.MAIN);
        }
    }

    private boolean venueSkip(AsyncIslandPlayerTicks.PlayerState s) {
        synchronized (s) {
            return AsyncIslandPlayerTicks.venueListenerSkipLocked(s, listener, body, s.session.view().phase());
        }
    }

    // ---- the ledger of kept listener ticks ----------------------------------------------------------

    @Test
    void theLedgerBalancesOverEveryResolution() throws Exception {
        long arms0 = arms();
        long resolved0 = resolved();

        // recovered: kept at its bound, then Main queues an entity body of T.
        AsyncIslandPlayerTicks.PlayerState recovered = keep("timeout", island);
        recovered.mainIngressScheduled = true;
        synchronized (recovered) {
            call("appendSkippedListenerLocked", new Class<?>[]{AsyncIslandPlayerTicks.PlayerState.class,
                    ServerGamePacketListenerImpl.class, int.class}, recovered, listener,
                    AsyncIslandPlayerTicks.APPEND_DETACHED_FALLBACK);
        }
        assertTrue(recovered.lateSkips.isEmpty());
        assertEquals(1, recovered.mainIngress.size());

        // island ran: its unit of T ended and the player's last island turn is T.
        IslandRegistry.PIsland ran = new IslandRegistry.PIsland(912L, 0L);
        AsyncIslandPlayerTicks.PlayerState islandRan = keep("unitEnded", ran);
        ran.logicalTick = T;
        islandRan.lastIslandTurnL = T;
        long islandRan0 = AsyncIslandPlayerTicks.SKIP_LATE_ISLAND_RAN.sum();
        resolveAtLanding(islandRan);
        assertEquals(islandRan0 + 1, AsyncIslandPlayerTicks.SKIP_LATE_ISLAND_RAN.sum());
        assertTrue(islandRan.lateSkips.isEmpty());

        // lost: the unit of T ended without the turn and without an entity body of T.
        IslandRegistry.PIsland ended = new IslandRegistry.PIsland(913L, 0L);
        AsyncIslandPlayerTicks.PlayerState lost = keep("sweep", ended);
        ended.logicalTick = T;
        lost.lastIslandTurnL = T - 1;
        long lost0 = AsyncIslandPlayerTicks.SKIP_LOST.sum();
        resolveAtLanding(lost);
        assertEquals(lost0 + 1, AsyncIslandPlayerTicks.SKIP_LOST.sum());
        assertTrue(lost.lateSkips.isEmpty());
        assertTrue(AsyncIslandPlayerTicks.lastSkipLoss.startsWith("t:" + T + ";cause:sweep"),
                AsyncIslandPlayerTicks.lastSkipLoss);

        // open: the unit of T has not ended yet; it stays armed.
        IslandRegistry.PIsland behind = new IslandRegistry.PIsland(914L, 0L);
        AsyncIslandPlayerTicks.PlayerState open = keep("timeout", behind);
        behind.logicalTick = T - 1;
        resolveAtLanding(open);
        assertEquals(1, open.lateSkips.size());

        // overwrite: a later skip of the same player keeps the earlier one armed.
        AsyncIslandPlayerTicks.PlayerState overwritten = new AsyncIslandPlayerTicks.PlayerState();
        synchronized (overwritten) {
            noteSkip(overwritten);
            MainClock.publishForTest(T + 1, 0L, 50_000_000L);
            noteSkip(overwritten);
        }
        assertEquals(1, overwritten.lateSkips.size());
        assertEquals(T + 1, overwritten.connSkippedL);
        MainClock.publishForTest(T, 0L, 50_000_000L);

        assertEquals(5, arms() - arms0, "five kept ticks were armed");
        assertEquals(arms() - arms0, resolved() - resolved0,
                "timeout + unitEnded + sweep + overwrite = islandRan + recovered + lost + abandoned + open");
    }

    @Test
    void aKeptTickIsDroppedAfterItsLongestLife() throws Exception {
        IslandRegistry.PIsland stuck = new IslandRegistry.PIsland(915L, 0L);
        AsyncIslandPlayerTicks.PlayerState kept = keep("timeout", stuck);
        stuck.logicalTick = T - 1;
        MainClock.publishForTest(T + 201, 0L, 50_000_000L);
        long lost0 = AsyncIslandPlayerTicks.SKIP_LOST.sum();
        resolveAtLanding(kept);
        assertEquals(lost0 + 1, AsyncIslandPlayerTicks.SKIP_LOST.sum());
        assertTrue(kept.lateSkips.isEmpty());
    }

    @Test
    void aKeptTickOfAnotherTickIsNotRecoveredByThisEntityBody() throws Exception {
        AsyncIslandPlayerTicks.PlayerState kept = keep("timeout", island);
        kept.mainIngressScheduled = true;
        MainClock.publishForTest(T + 1, 0L, 50_000_000L);
        synchronized (kept) {
            call("appendSkippedListenerLocked", new Class<?>[]{AsyncIslandPlayerTicks.PlayerState.class,
                    ServerGamePacketListenerImpl.class, int.class}, kept, listener,
                    AsyncIslandPlayerTicks.APPEND_DETACHED_FALLBACK);
        }
        assertEquals(1, kept.lateSkips.size(), "the entity body of T+1 does not carry the doTick of T");
        assertTrue(kept.mainIngress.isEmpty());
    }

    // ---- one listener tick per connection and tick, whoever runs it ------------------------------------

    /** A rider left its vehicle in the body Main ran; no island ticks the player again in this tick. */
    @Test
    void theListenerTickFollowsTheBodyMainRanWithTheVehicle() throws Exception {
        long lost = AsyncIslandPlayerTicks.SKIP_LOST.sum();
        try (var f = new NestedMainCommandTaskTest.Fixture()) {
            f.withIngressMain(() -> {
                f.b.connection = f.a.connection;
                f.a.connection.player = f.b;
                var rider = f.a.state;
                List<Long> ticks = new ArrayList<>();
                synchronized (rider) {
                    call("noteConnSkipLocked", new Class<?>[]{AsyncIslandPlayerTicks.PlayerState.class,
                            ServerGamePacketListenerImpl.class, Runnable.class, IslandPlayerTurnSession.Phase.class},
                            rider, f.b.connection, (Runnable) () -> ticks.add(T), IslandPlayerTurnSession.Phase.MAIN);
                    call("lateSkipLocked", new Class<?>[]{AsyncIslandPlayerTicks.PlayerState.class,
                            IslandRegistry.PIsland.class, String.class}, rider, f.island, "unitEnded");
                    call("clearConnSkipLocked", new Class<?>[]{AsyncIslandPlayerTicks.PlayerState.class}, rider);
                }
                AsyncIslandPlayerTicks.noteMainEntityBody(f.b);
                assertTrue(rider.mainBodies.contains(T));
                assertFalse(f.b.state.mainBodies.contains(T));
                f.island.logicalTick = T;
                resolveAtLanding(rider);
                resolveAtLanding(rider);
                f.runAll(List.of());
                assertEquals(List.of(T), ticks, "the landing recovers exactly one listener tick");
                assertEquals(lost, AsyncIslandPlayerTicks.SKIP_LOST.sum());
            });
        }
        island.logicalTick = T;

        // The island's pass came to the player behind the vehicle and ran the whole turn.
        AsyncIslandPlayerTicks.PlayerState again = keep("unitEnded", island);
        again.mainBodies.add(T);
        again.lastIslandTurnL = T;
        resolveAtLanding(again);
        assertTrue(again.mainIngress.isEmpty());

        // The body of another tick does not carry this one.
        AsyncIslandPlayerTicks.PlayerState earlier = keep("unitEnded", island);
        earlier.mainBodies.add(T - 1);
        resolveAtLanding(earlier);
        assertTrue(earlier.mainIngress.isEmpty());
        assertEquals(lost + 1, AsyncIslandPlayerTicks.SKIP_LOST.sum());

        // An island that catches up brings the bodies of several ticks before Main comes to its landing.
        AsyncIslandPlayerTicks.PlayerState behind = keep("unitEnded", island);
        behind.mainIngressScheduled = true;
        behind.mainBodies.add(T);
        behind.mainBodies.add(T + 1);
        resolveAtLanding(behind);
        assertEquals(1, behind.mainIngress.size());
    }

    @Test
    void anIslandLeavesOutTheListenerTickMainRanBeforeItAdmittedThePlayer() {
        assertFalse(AsyncIslandPlayerTicks.mainRanListenerAheadLocked(state, T));
        state.mainListeners.add(T);
        assertTrue(AsyncIslandPlayerTicks.mainRanListenerAheadLocked(state, T));
        assertFalse(AsyncIslandPlayerTicks.mainRanListenerAheadLocked(state, T - 1), "a lagging island's own tick");
        MainClock.resetForTest();
        assertFalse(AsyncIslandPlayerTicks.mainRanListenerAheadLocked(state, T), "islands on the wall clock");
    }

    @Test
    void anIslandThatLagsLeavesOutOneListenerTickForEachTickMainWasAhead() {
        for (long l = T; l < T + 4; l++) state.mainListeners.add(l);
        MainClock.publishForTest(T + 4, 0L, 50_000_000L);
        for (long l = T; l < T + 4; l++) assertTrue(AsyncIslandPlayerTicks.mainRanListenerAheadLocked(state, l));
        assertFalse(AsyncIslandPlayerTicks.mainRanListenerAheadLocked(state, T + 4), "from here on it is in step");

        MainClock.publishForTest(T + 5, 0L, 50_000_000L);
        assertFalse(AsyncIslandPlayerTicks.mainRanListenerAheadLocked(state, T), "no standstill on an overloaded island");
        assertTrue(AsyncIslandPlayerTicks.mainRanListenerAheadLocked(state, T + 1));
    }

    @Test
    void aVehicleOnAnOverloadedIslandBringsNoListenerTicks() throws Exception {
        try (var f = new NestedMainCommandTaskTest.Fixture()) {
            f.withIngressMain(() -> {
                var rider = f.a.state;
                rider.islandListener = f.a.connection;
                rider.islandListenerBody = body;
                rider.islandListeners.add(T);
                rider.islandListeners.add(T + 1);
                MainClock.publishForTest(T + 5, 0L, 50_000_000L);
                java.util.function.BooleanSupplier vehicle = () -> {
                    AsyncIslandPlayerTicks.noteMainEntityBody(f.a);
                    return true;
                };
                IslandClock.callWithRoutedOwnerTime(T, vehicle);
                assertTrue(rider.mainIngress.isEmpty(), "they would come on top of those of Main's connection tick");
                IslandClock.callWithRoutedOwnerTime(T + 1, vehicle);
                assertEquals(1, rider.mainIngress.size());
                rider.mainIngress.clear();
                f.mainTasks.clear();
            });
        }
    }

    @Test
    void theIslandsListenerTicksAreHandedOverOncePerTickAndToTheirConnection() throws Exception {
        for (long l = T; l < T + 3; l++) {
            MainClock.publishForTest(l, 0L, 50_000_000L);
            noteIslandListener(state);
        }
        state.mainIngressScheduled = true;
        appendOf(T + 1);
        appendOf(T + 1);
        assertEquals(1, state.mainIngress.size(), "once");
        appendOf(T + 3);
        assertEquals(1, state.mainIngress.size(), "Main has not come to that tick");
        appendOf(T);
        appendOf(T + 2);
        assertEquals(List.of(body, body, body), listenerTicks(), "a lagging island may cut the turns of several ticks");

        var other = (ServerGamePacketListenerImpl) unsafe.allocateInstance(ServerGamePacketListenerImpl.class);
        other.player = player;
        MainClock.publishForTest(T + 3, 0L, 50_000_000L);
        noteIslandListener(state);
        synchronized (state) {
            call("appendSkippedListenerLocked", APPEND_TYPES, state, other, 0, T + 3);
        }
        assertEquals(3, state.mainIngress.size());

        state.lastIslandTurnL = T + 4;
        MainClock.publishForTest(T + 4, 0L, 50_000_000L);
        noteIslandListener(state);
        appendOf(T + 4);
        assertEquals(3, state.mainIngress.size(), "the island had already run that turn");
    }

    @Test
    void mainNotesTheBodyItRanAndANewPlayerStartsWithTheNextTick() throws Exception {
        try (var f = new NestedMainCommandTaskTest.Fixture()) {
            f.withIngressMain(() -> {
                AsyncIslandPlayerTicks.noteMainEntityBody(f.a);
                assertTrue(f.a.state.mainBodies.contains(T));

                AsyncIslandPlayerTicks.noteRespawn(f.a);
                assertEquals(Long.MIN_VALUE, f.a.state.handoffSourceL, "the connection tick is still to come");
                f.a.state.mainListeners.add(T);
                AsyncIslandPlayerTicks.noteRespawn(f.a);
                assertEquals(T, f.a.state.handoffSourceL, "the old player had the listener tick of T");
                assertEquals(T, f.a.state.handoffSourceMainL);

                // Queued behind the respawn packet, it is the new player's.
                f.b.state.mainListeners.add(T);
                f.b.state.mainIngress.add(AsyncIslandPlayerTicks.InboundPacket.listenerTick(f.b.connection, () -> {}));
                AsyncIslandPlayerTicks.noteRespawn(f.b);
                assertEquals(Long.MIN_VALUE, f.b.state.handoffSourceL);
                f.b.state.mainIngress.clear();
            });
        }
    }

    @Test
    void aRidersMainBodyAfterRespawnKeepsTheExistingListenersTurn() throws Exception {
        try (var f = new NestedMainCommandTaskTest.Fixture()) {
            f.withIngressMain(() -> {
                f.b.connection = f.a.connection;
                f.a.connection.player = f.b;
                var rider = f.a.state;
                var ticks = new ArrayList<Long>();
                AsyncIslandPlayerTicks.runMainListenerTick(f.b.connection, () -> ticks.add(T));
                assertEquals(List.of(T), ticks, "control: Main can tick the replacement's listener");

                MainClock.publishForTest(T + 1, 0L, 50_000_000L);
                rider.islandListener = f.b.connection;
                rider.islandListenerBody = () -> ticks.add(T + 1);
                rider.islandListeners.add(T + 1);
                AsyncIslandPlayerTicks.noteMainEntityBody(f.b);
                f.runAll(List.of());

                assertEquals(List.of(T, T + 1), ticks, "the vehicle body must bring the owed listener tick");
                assertTrue(rider.mainBodies.contains(T + 1), "the listener owns the body receipt");
                assertFalse(f.b.state.mainBodies.contains(T + 1), "the replacement's fresh state is not used");
            });
        }
    }

    private static final Class<?>[] APPEND_TYPES = {AsyncIslandPlayerTicks.PlayerState.class,
            ServerGamePacketListenerImpl.class, int.class, long.class};

    private void appendOf(long l) throws Exception {
        synchronized (state) {
            call("appendSkippedListenerLocked", APPEND_TYPES, state, listener, 0, l);
        }
    }

    private void noteIslandListener(AsyncIslandPlayerTicks.PlayerState s) throws Exception {
        synchronized (s) {
            call("noteIslandListenerLocked", new Class<?>[]{AsyncIslandPlayerTicks.PlayerState.class,
                    ServerGamePacketListenerImpl.class, Runnable.class}, s, listener, body);
        }
    }

    // ---- helpers -----------------------------------------------------------------------------------

    private static long arms() {
        return AsyncIslandPlayerTicks.SKIP_LATE_TIMEOUT.sum() + AsyncIslandPlayerTicks.SKIP_LATE_UNIT_ENDED.sum()
                + AsyncIslandPlayerTicks.SKIP_LATE_SWEEP.sum() + AsyncIslandPlayerTicks.SKIP_LATE_OVERWRITE.sum();
    }

    private static long resolved() {
        return AsyncIslandPlayerTicks.SKIP_LATE_ISLAND_RAN.sum() + AsyncIslandPlayerTicks.SKIP_LATE_RECOVERED.sum()
                + AsyncIslandPlayerTicks.SKIP_LOST.sum() + AsyncIslandPlayerTicks.SKIP_LATE_ABANDONED.sum()
                + AsyncIslandPlayerTicks.SKIP_LATE_OPEN.sum();
    }

    /** A fresh player state whose skipped listener tick of T is kept past its wait for {@code cause}. */
    private AsyncIslandPlayerTicks.PlayerState keep(String cause, IslandRegistry.PIsland venue) throws Exception {
        AsyncIslandPlayerTicks.PlayerState s = new AsyncIslandPlayerTicks.PlayerState();
        synchronized (s) {
            noteSkip(s);
            call("lateSkipLocked", new Class<?>[]{AsyncIslandPlayerTicks.PlayerState.class,
                    IslandRegistry.PIsland.class, String.class}, s, venue, cause);
            call("clearConnSkipLocked", new Class<?>[]{AsyncIslandPlayerTicks.PlayerState.class}, s);
        }
        assertEquals(1, s.lateSkips.size());
        return s;
    }

    private void resolveAtLanding(AsyncIslandPlayerTicks.PlayerState s) throws Exception {
        synchronized (s) {
            call("lateSkipResolveAtLanding", new Class<?>[]{AsyncIslandPlayerTicks.PlayerState.class}, s);
        }
    }

    private void noteSkip() throws Exception {
        synchronized (state) {
            noteSkip(state);
        }
        assertEquals(T, state.connSkippedL);
    }

    private void noteSkip(AsyncIslandPlayerTicks.PlayerState s) throws Exception {
        call("noteConnSkipLocked", new Class<?>[]{AsyncIslandPlayerTicks.PlayerState.class,
                ServerGamePacketListenerImpl.class, Runnable.class, IslandPlayerTurnSession.Phase.class},
                s, listener, body, s.session.view().phase());
    }

    private void assertEntityBodyThenListenerTick() throws Exception {
        assertEntityBodyThenListenerTick(state, body);
    }

    private static void assertEntityBodyThenListenerTick(AsyncIslandPlayerTicks.PlayerState s, Runnable body)
            throws Exception {
        List<Object> queued = new ArrayList<>(s.mainIngress);
        assertEquals(2, queued.size(), () -> "entity body, then the listener tick: " + describe(queued));
        assertTrue((boolean) accessor(queued.get(0), "entityOrdinal"), "first the entity body");
        assertSame(body, accessor(queued.get(1), "listenerTick"), "then the listener tick of T");
        assertEquals(Long.MIN_VALUE, s.connSkippedL, "the note is consumed");
    }

    /** The kinds of queued Main ingress entries (their records print the player, which has no profile here). */
    private static String describe(List<Object> queued) {
        List<String> kinds = new ArrayList<>();
        for (Object entry : queued) {
            try {
                if ((boolean) accessor(entry, "entityOrdinal")) kinds.add("entity body");
                else if (accessor(entry, "listenerTick") != null) kinds.add("listener tick");
                else kinds.add("packet");
            } catch (Exception e) {
                kinds.add(entry.getClass().getSimpleName());
            }
        }
        return kinds.toString();
    }

    private List<Runnable> listenerTicks() throws Exception {
        List<Runnable> ticks = new ArrayList<>();
        for (Object inbound : state.mainIngress) {
            Object tick = accessor(inbound, "listenerTick");
            if (tick != null) ticks.add((Runnable) tick);
        }
        return ticks;
    }

    private static Object accessor(Object record, String name) throws Exception {
        Method m = record.getClass().getDeclaredMethod(name);
        m.setAccessible(true);
        return m.invoke(record);
    }

    private static Object call(String name, Class<?>[] types, Object... args) throws Exception {
        Method m = AsyncIslandPlayerTicks.class.getDeclaredMethod(name, types);
        m.setAccessible(true);
        try {
            return m.invoke(null, args);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof Exception x) throw x;
            throw (Error) e.getCause();
        }
    }

    /**
     * The scheduler state {@code markMainFallback} needs: an active scheduler with one level whose
     * islands run on their own clocks, A5 enabled, a player and listener of the mixin interfaces.
     */
    private final class AsyncFixture implements AutoCloseable {
        final AsyncIslandPlayerTicks.PlayerState state = new AsyncIslandPlayerTicks.PlayerState();
        final TestPlayer player;
        final TestListener listener;
        final ServerLevel level;
        final RegionizedServer runtime;
        final IslandPlayerTurnSession.OwnerStamp owner;
        final Map<ServerLevel, RegionizedServer> levels;
        final Object previousActive;
        final Object previousFailure;
        final Object previousEnabled;

        @SuppressWarnings("unchecked")
        AsyncFixture() throws Exception {
            level = (ServerLevel) unsafe.allocateInstance(ServerLevel.class);
            runtime = (RegionizedServer) unsafe.allocateInstance(RegionizedServer.class);
            field(RegionizedServer.class, "level").set(runtime, level);
            ThreadedRegionizer regionizer = new ThreadedRegionizer(level, new RegionGrid(3));
            regionizer.owner = runtime;
            field(RegionizedServer.class, "regionizer").set(runtime, regionizer);
            field(RegionizedServer.class, "islandRegistry").set(runtime, new IslandRegistry());
            runtime.asyncActive = true;
            player = (TestPlayer) unsafe.allocateInstance(TestPlayer.class);
            player.localLevel = level;
            player.state = state;
            listener = (TestListener) unsafe.allocateInstance(TestListener.class);
            listener.state = state;
            listener.player = player;
            player.connection = listener;
            owner = new IslandPlayerTurnSession.OwnerStamp(player, listener, island, island.id, island.gen,
                    new EpochDomain(), 0L, 1L, IslandPlayerTurnSession.PlayerKind.REAL);
            levels = (Map<ServerLevel, RegionizedServer>) field(RegionScheduler.class, "PER_LEVEL").get(null);
            previousActive = field(RegionScheduler.class, "active").get(null);
            previousFailure = field(RegionScheduler.class, "orphanFatalFailure").get(null);
            previousEnabled = field(RegionalPlayerEntityTicksV2.class, "enabled").get(null);
            assertNull(field(RegionScheduler.class, "pool").get(null), "requires no live scheduler generation");
            field(RegionScheduler.class, "active").set(null, true);
            field(RegionScheduler.class, "orphanFatalFailure").set(null, null);
            field(RegionalPlayerEntityTicksV2.class, "enabled").set(null, true);
            levels.put(level, runtime);
            assertTrue(AsyncIslandPlayerTicks.enabledForAsync());
        }

        void noteSkip() throws Exception {
            synchronized (state) {
                call("noteConnSkipLocked", new Class<?>[]{AsyncIslandPlayerTicks.PlayerState.class,
                        ServerGamePacketListenerImpl.class, Runnable.class, IslandPlayerTurnSession.Phase.class},
                        state, listener, body, state.session.view().phase());
            }
            assertEquals(T, state.connSkippedL);
        }

        boolean markMainFallback() throws Exception {
            return (boolean) call("markMainFallback", new Class<?>[]{ServerPlayer.class, boolean.class,
                    String.class}, player, true, "test");
        }

        /**
         * Path d appends, then publishes the Main handoff, which needs a running server to schedule
         * its closer; this fixture has none. The append is what the test checks.
         */
        void markMainFallbackTolerantOfPublication() throws Exception {
            try {
                markMainFallback();
            } catch (IllegalStateException e) {
                assertNotNull(e.getMessage());
                assertTrue(state.mainIngress.size() >= 2,
                        "the failure came after the append: " + e.getMessage());
            }
        }

        void assertEntityBodyThenListenerTick() throws Exception {
            List<Object> queued = new ArrayList<>(state.mainIngress);
            assertTrue(queued.size() >= 2, () -> "entity body, then the listener tick: " + describe(queued));
            assertTrue((boolean) accessor(queued.get(0), "entityOrdinal"), "first the entity body");
            assertSame(body, accessor(queued.get(1), "listenerTick"), "then the listener tick of T");
            assertEquals(Long.MIN_VALUE, state.connSkippedL, "the note is consumed");
        }

        @Override
        public void close() throws Exception {
            levels.remove(level, runtime);
            field(RegionScheduler.class, "active").set(null, previousActive);
            field(RegionScheduler.class, "orphanFatalFailure").set(null, previousFailure);
            field(RegionalPlayerEntityTicksV2.class, "enabled").set(null, previousEnabled);
        }
    }

    private static final class TestPlayer extends ServerPlayer
            implements AsyncIslandPlayerAccess, PlayerTickPhaseStamp {
        ServerLevel localLevel;
        AsyncIslandPlayerTicks.PlayerState state;
        long lifecycle;

        private TestPlayer() {
            super(null, null, null, null);
        }

        @Override public ServerLevel level() { return localLevel; }
        @Override public AsyncIslandPlayerTicks.PlayerState fabrolia$asyncIslandPlayerState() { return state; }
        @Override public long fabrolia$playerLifecycleEpoch() { return lifecycle; }
        @Override public void fabrolia$bumpPlayerLifecycleEpoch() { lifecycle++; }
    }

    private static final class TestListener extends ServerGamePacketListenerImpl
            implements AsyncIslandListenerAccess {
        AsyncIslandPlayerTicks.PlayerState state;

        private TestListener() {
            super(null, null, null, null);
        }

        @Override public AsyncIslandPlayerTicks.PlayerState fabrolia$asyncIslandPlayerState() { return state; }
        @Override public boolean fabrolia$bindAsyncIslandPlayerState(AsyncIslandPlayerTicks.PlayerState expected) {
            if (state != null) return false;
            state = expected;
            return true;
        }
        @Override public boolean fabrolia$unbindAsyncIslandPlayerState(AsyncIslandPlayerTicks.PlayerState expected) {
            if (state != expected) return false;
            state = null;
            return true;
        }
    }
}
