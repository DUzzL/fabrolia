package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.unsafe;

/**
 * FIX11 c3 (C): the players of an island tick L after the observer islands ran their command phases
 * of L. Pure tests of the gate, the published progress and the bounds; wiring tests of the hooks.
 */
class PlayerTickOrderTest {
    private static final long MS = 1_000_000L;

    @BeforeEach
    void enabled() {
        assumeTrue(PlayerTickOrder.ENABLED, "player order on (default)");
        PlayerTickOrder.reset();
    }

    @AfterEach
    void reset() {
        PlayerTickOrder.reset();
    }

    private static IslandRegistry.PIsland island(long id, long completed) {
        IslandRegistry.PIsland island = new IslandRegistry.PIsland(id, 0L);
        island.logicalTick = completed;
        return island;
    }

    private static void addPlayer(IslandRegistry.PIsland island) throws Exception {
        island.playerStates.add((AsyncIslandPlayerTicks.PlayerState)
                unsafe().allocateInstance(AsyncIslandPlayerTicks.PlayerState.class));
    }

    @Test
    void playersWaitForTheObserversCommandPhasesOfTheirTick() throws Exception {
        IslandRegistry.PIsland players = island(1, 99);
        addPlayer(players);
        IslandRegistry.PIsland observer = island(2, 99);
        PlayerTickOrder.noteObserver(observer);
        long now = observer.commandRunNanos + MS;
        assertTrue(PlayerTickOrder.pending(players, 100, now, false, false),
                "unit 100 waits for the observer's 100");
        // The observer passes its block events of tick 100 (before its entity phase).
        observer.commandsDoneL = 100;
        assertTrue(PlayerTickOrder.done(observer, 100));
        assertFalse(PlayerTickOrder.pending(players, 100, now + 2 * MS, false, false));
        // A completed unit counts as published too.
        observer.commandsDoneL = Long.MIN_VALUE;
        observer.logicalTick = 100;
        assertTrue(PlayerTickOrder.done(observer, 100));
    }

    @Test
    void aLaggingRetiredOrStaleObserverIsNotWaitedFor() throws Exception {
        IslandRegistry.PIsland players = island(1, 99);
        addPlayer(players);
        IslandRegistry.PIsland lagging = island(2, 96);
        PlayerTickOrder.noteObserver(lagging);
        long now = lagging.commandRunNanos + MS;
        long lagging0 = PlayerTickOrder.LAGGING.sum();
        assertFalse(PlayerTickOrder.pending(players, 100, now, false, true),
                "an observer three ticks behind runs on another timeline");
        assertEquals(lagging0 + 1, PlayerTickOrder.LAGGING.sum());
        IslandRegistry.PIsland retired = island(3, 99);
        PlayerTickOrder.noteObserver(retired);
        retired.retired = true;
        assertFalse(PlayerTickOrder.pending(players, 100, now, false, false));
        IslandRegistry.PIsland stale = island(4, 99);
        PlayerTickOrder.noteObserver(stale);
        assertFalse(PlayerTickOrder.pending(players, 100,
                stale.commandRunNanos + PlayerTickOrder.OBSERVER_KEEP_NANOS + 1, false, false),
                "no command run for longer than the keep time");
    }

    @Test
    void anObserverWithPlayersParksAndAFullPoolNeverParks() throws Exception {
        IslandRegistry.PIsland self = island(1, 99);
        addPlayer(self);
        PlayerTickOrder.noteObserver(self);
        IslandRegistry.PIsland other = island(2, 99);
        PlayerTickOrder.noteObserver(other);
        // Before its entity phase it publishes its own tick first, then would park for the other
        // observer. Without a free worker (no pool here: workers - 1 = 0) it does not park.
        long capped0 = PlayerTickOrder.PARK_CAPPED.sum();
        long parks0 = PlayerTickOrder.PARKS.sum();
        PlayerTickOrder.beforeEntityPhase(null, self);
        assertEquals(100L, self.commandsDoneL, "published before any wait");
        assertEquals(capped0 + 1, PlayerTickOrder.PARK_CAPPED.sum(), "all workers parked: counted, no park");
        assertEquals(parks0, PlayerTickOrder.PARKS.sum());
    }

    @Test
    void aNonObserverWithPlayersParksBeforeItsEntityPhase() throws Exception {
        IslandRegistry.PIsland players = island(1, 99);
        addPlayer(players);
        IslandRegistry.PIsland observer = island(2, 99);
        PlayerTickOrder.noteObserver(observer);
        long checks0 = PlayerTickOrder.PARK_CHECKS.sum();
        long capped0 = PlayerTickOrder.PARK_CAPPED.sum();
        PlayerTickOrder.beforeEntityPhase(null, players);
        assertEquals(checks0 + 1, PlayerTickOrder.PARK_CHECKS.sum(), "the entity phase of 100 is ordered");
        assertEquals(capped0 + 1, PlayerTickOrder.PARK_CAPPED.sum(), "it would park (no pool here: capped)");
        observer.commandsDoneL = 100;
        long capped1 = PlayerTickOrder.PARK_CAPPED.sum();
        PlayerTickOrder.beforeEntityPhase(null, players);
        assertEquals(capped1, PlayerTickOrder.PARK_CAPPED.sum(), "the observer published 100: no park");
    }

    @Test
    void routedBodiesObservePlayersOnlyWhenTheirCommandCan() {
        PlayerObservation.resetForTest();
        IslandCommands.Invocation marker = new IslandCommands.Invocation("command_block", 1,
                "kill @e[type=minecraft:marker,tag=x,limit=1]");
        assertFalse(PlayerTickOrder.observes(marker));
        assertEquals(2, marker.observesPlayers, "a fixed verdict is kept");
        IslandCommands.Invocation name = new IslandCommands.Invocation("command_block", 1,
                "scoreboard players get Bot1 f11pt");
        assertFalse(PlayerTickOrder.observes(name));
        assertEquals(0, name.observesPlayers, "a bare name is checked again (the player can log in)");
        IslandCommands.Invocation fn = new IslandCommands.Invocation("function", 1, "function head");
        assertTrue(PlayerTickOrder.observes(fn), "an escalated function pass always can");
        IslandRegistry.PIsland island = island(3, 99);
        PlayerTickOrder.noteRouted(island, marker);
        assertFalse(PlayerTickOrder.observer(island, System.nanoTime()), "no observer from a marker kill");
        PlayerTickOrder.noteRouted(island, fn);
        assertTrue(PlayerTickOrder.observer(island, System.nanoTime()));
    }

    @Test
    void deferralWithoutLevelsNeverHoldsABody() {
        IslandCommands.Invocation fn = new IslandCommands.Invocation("function", 1, "function head");
        long defers0 = PlayerTickOrder.DEFERS.sum();
        assertFalse(PlayerTickOrder.deferRouted(fn, 100, System.nanoTime()), "no island with players");
        assertFalse(PlayerTickOrder.mustWaitForPlayers(fn, 100));
        assertFalse(PlayerTickOrder.deferRouted(fn, Long.MIN_VALUE, System.nanoTime()), "no owner tick");
        assertFalse(PlayerTickOrder.deferredNow(fn, 100, System.nanoTime()), "FIX11 c5: the side-effect-free check");
        assertEquals(defers0, PlayerTickOrder.DEFERS.sum());
    }

    private static FunctionPlan planOf(String... lines) {
        java.util.ArrayList<FunctionPlan.LinePlan> plans = new java.util.ArrayList<>();
        for (int i = 0; i < lines.length; i++) {
            plans.add(new FunctionPlan.LinePlan(i, i + 1, lines[i], FunctionPlan.LineKind.GLOBAL, "test", -1, null,
                    java.util.List.of(), false, java.util.List.of(), null, null));
        }
        FunctionPlan.RootPlan root = new FunctionPlan.RootPlan(null, null, FunctionPlan.Role.TICK, false, null,
                java.util.List.copyOf(plans));
        return new FunctionPlan(java.util.List.of(root), java.util.Map.of(), java.util.Set.of(), java.util.Set.of(),
                java.util.List.of());
    }

    @Test
    void theHeadWaitsOnlyForRootsThatCanObserveAPlayer() {
        PlayerObservation.resetForTest();
        try {
            assertFalse(PlayerTickOrder.rootObservesPlayers(
                    planOf("scoreboard players add #t obj 1", "setblock 0 64 0 minecraft:stone"), null));
            assertTrue(PlayerTickOrder.rootObservesPlayers(
                    planOf("scoreboard players add #t obj 1", "execute store result score #p obj run data get entity @p Air"),
                    null));
            assertTrue(PlayerTickOrder.rootObservesPlayers(planOf("function ns:body"), null), "a call can");
            assertTrue(PlayerTickOrder.rootObservesPlayers(planOf(), null), "no analysed lines: it can");
            FunctionPlan named = planOf("scoreboard players get Bot1 f11pt");
            assertFalse(PlayerTickOrder.rootObservesPlayers(named, null));
            PlayerObservation.setOnlineForTest(java.util.Set.of("bot1"));
            assertTrue(PlayerTickOrder.rootObservesPlayers(named, null), "a name of an online player");
        } finally {
            PlayerObservation.resetForTest();
        }
    }

    @Test
    void anIslandWithoutPlayersOnlyPublishes() {
        IslandRegistry.PIsland observer = island(2, 41);
        PlayerTickOrder.noteObserver(observer);
        long checks0 = PlayerTickOrder.PARK_CHECKS.sum();
        PlayerTickOrder.beforeEntityPhase(null, observer);
        assertEquals(42L, observer.commandsDoneL);
        assertEquals(checks0, PlayerTickOrder.PARK_CHECKS.sum());
    }

    @Test
    void anArrivingPlayerOrdersTheUnitItAttachesIn() {
        IslandRegistry.PIsland arrival = island(1, 99);
        IslandRegistry.PIsland observer = island(2, 99);
        PlayerTickOrder.noteObserver(observer);
        assertFalse(PlayerTickOrder.hasPlayers(arrival));
        long checks0 = PlayerTickOrder.PARK_CHECKS.sum();
        PlayerTickOrder.beforeEntityPhase(null, arrival);
        assertEquals(checks0, PlayerTickOrder.PARK_CHECKS.sum(), "no player listed, no arrival marked");
        // Main's publish of tick 100 found a player between owners in this island's chunks.
        arrival.playerArrivalL = 100;
        assertTrue(PlayerTickOrder.hasPlayers(arrival));
        long capped0 = PlayerTickOrder.PARK_CAPPED.sum();
        PlayerTickOrder.beforeEntityPhase(null, arrival);
        assertEquals(checks0 + 1, PlayerTickOrder.PARK_CHECKS.sum(), "unit 100 attaches the player: ordered");
        assertEquals(capped0 + 1, PlayerTickOrder.PARK_CAPPED.sum(), "would park (no pool here: capped)");
        observer.commandsDoneL = 100;
        long capped1 = PlayerTickOrder.PARK_CAPPED.sum();
        PlayerTickOrder.beforeEntityPhase(null, arrival);
        assertEquals(capped1, PlayerTickOrder.PARK_CAPPED.sum(), "observer published 100: no park");
        // The mark covers that tick only; the next publish marks again while the player is between owners.
        arrival.logicalTick = 100;
        assertFalse(PlayerTickOrder.hasPlayers(arrival));
    }

    @Test
    void aLifecycleHandoffOwesTheTickOnlyOnCadence() {
        assertTrue(AsyncIslandPlayerTicks.owesTick(false, 99, 100), "ticked 99, Main at 100: owes 100");
        assertFalse(AsyncIslandPlayerTicks.owesTick(false, 100, 100), "already ticked 100 (c2 order)");
        assertFalse(AsyncIslandPlayerTicks.owesTick(true, 99, 100), "inside its own turn: the A5 in-turn rule");
        assertFalse(AsyncIslandPlayerTicks.owesTick(false, 97, 100), "held behind: not handled");
        assertFalse(AsyncIslandPlayerTicks.owesTick(false, Long.MIN_VALUE, 100));
        assertFalse(AsyncIslandPlayerTicks.owesTick(false, 99, Long.MIN_VALUE));
    }

    @Test
    void anObserverAheadOfAPlayerIslandIsCounted() {
        IslandRegistry.PIsland players = island(1, 99);
        players.playerArrivalL = 100;
        IslandRegistry.PIsland observer = island(2, 100);
        PlayerTickOrder.noteObserver(observer);
        observer.commandsDoneL = 101;
        long overtaken0 = PlayerTickOrder.OVERTAKEN.sum();
        PlayerTickOrder.beforeEntityPhase(null, players);
        assertEquals(overtaken0 + 1, PlayerTickOrder.OVERTAKEN.sum(), "the observer ran 101 before these players ran 100");
    }

    @Test
    void ownedTickWiring() throws Exception {
        String late = Files.readString(Path.of(
                "src/main/java/com/axalotl/fabrolia/common/regions/AsyncIslandPlayerTicks.java"));
        int body = late.indexOf("private static boolean runOneLateBody(IslandRegistry.PIsland island)");
        int tick = late.indexOf("long turnL = IslandClock.contextTime();", body);
        assertTrue(tick > body && late.indexOf("pending.state.lastIslandTurnL = turnL;", tick) > tick,
                "the late turn stamps its tick");
        int mutation = late.indexOf("static void invalidateForLifecycleMutation(");
        int owes = late.indexOf("owesCurrentTickLocked(state, turn != null && turn.player == player)", mutation);
        int owe = late.indexOf("oweHandoffTickLocked(state, player);", owes);
        assertTrue(mutation > 0 && owes > mutation && owe > owes, "an ISLAND_READY mutation owes the tick");
        int listener = late.indexOf("private static MainExecutionLease beginMainListenerTick(");
        assertTrue(late.indexOf("state.owedHandoffListenerL == MainClock.tick()", listener) > listener,
                "Main's connection tick queues the owed listener tick");
        String gate = Files.readString(Path.of(
                "src/main/java/com/axalotl/fabrolia/common/regions/LandingGate.java"));
        int marks = gate.indexOf("PlayerTickOrder.markArrivals(level.getServer(), time);");
        int publish = gate.indexOf("MainClock.publish(level.getServer(), time);");
        assertTrue(marks > 0 && publish > marks, "arrivals are marked before islands may start the tick");
        String v2 = Files.readString(Path.of(
                "src/main/java/com/axalotl/fabrolia/common/regions/RegionalPlayerEntityTicksV2.java"));
        assertTrue(v2.contains("PlayerTickOrder.beforeConnections(server);"), "Main-ticked players are counted");
    }

    @Test
    void wiring() throws Exception {
        String unit = Files.readString(Path.of(
                "src/main/java/com/axalotl/fabrolia/common/regions/IslandTickUnit.java"));
        int events = unit.indexOf("IslandBlockEvents.endUnitCapture(rs.level);");
        int order = unit.indexOf("PlayerTickOrder.beforeEntityPhase(rs, island);", events);
        int entities = unit.indexOf("d.handlingTickPhase = false; // vanilla flips before entities", events);
        assertTrue(events > 0 && order > events && entities > order,
                "published after the block events, before the entity phase (players between two turns)");
        String pacer = Files.readString(Path.of(
                "src/main/java/com/axalotl/fabrolia/common/regions/TemporalControl.java"));
        int fire = pacer.indexOf("private IslandTickUnit.AttemptReceipt fireLanding(Entry e)");
        int clock = pacer.indexOf("long wait = MainClock.gate(e.island, now);", fire);
        int admit = pacer.indexOf("gate.admit(OrderIds.landing(e.island)", fire);
        assertTrue(clock > fire && admit > clock, "Main clock, then landing");
        String late = Files.readString(Path.of(
                "src/main/java/com/axalotl/fabrolia/common/regions/AsyncIslandPlayerTicks.java"));
        int land = late.indexOf("static void landBeforeConnections(MinecraftServer server)");
        int landEnd = late.indexOf("\n    }\n", land);
        int skip = late.indexOf("private static void waitForSkippedTurns(");
        int skipEnd = late.indexOf("\n    }\n", skip);
        int handoffs = late.indexOf("private static boolean landSkipHandoffs(");
        int handoffsEnd = late.indexOf("\n    }\n", handoffs);
        // Owner question 13: Main's wait for a closed player's island turn, before its connection loop.
        int closed = late.indexOf("public static void awaitClosedPlayerTurns(MinecraftServer server) {");
        int closedEnd = late.indexOf("private static boolean closedTurnPending(", closed);
        int refs = 0;
        int closedRefs = 0;
        // Round 4: the server stop's settling lands a published closer as the landing does; no turn
        // runs any more there, so its bound is no wait inside a turn.
        int stop = late.indexOf("static void settleOwnWorkAtStop(ServerGamePacketListenerImpl listener) {");
        int stopEnd = late.indexOf("\n    }\n", stop);
        int stopRefs = 0;
        // The head of a frozen tick: no island unit runs a player's turn then, so its bound is none inside a turn either.
        int frozen = late.indexOf("static void landFrozenHandoffs(MinecraftServer server) {");
        int frozenEnd = late.indexOf("\n    }\n", frozen);
        int frozenRefs = 0;
        for (int i = late.indexOf("PlayerTickOrder."); i >= 0; i = late.indexOf("PlayerTickOrder.", i + 1)) {
            if (stop > 0 && i > stop && i < stopEnd) {
                assertTrue(late.startsWith("PlayerTickOrder.WAIT_NANOS", i), "the stop landing reads only the bound");
                stopRefs++;
                continue;
            }
            if (frozen > 0 && i > frozen && i < frozenEnd) {
                assertTrue(late.startsWith("PlayerTickOrder.WAIT_NANOS", i), "the frozen landing reads only the bound");
                frozenRefs++;
                continue;
            }
            if (closed > 0 && i > closed && i < closedEnd) {
                assertTrue(late.startsWith("PlayerTickOrder.WAIT_NANOS", i)
                                || late.startsWith("PlayerTickOrder.ACTIVE_TICKS", i),
                        "the closed-turn wait reads only the shared bound and the lag rule");
                closedRefs++;
                continue;
            }
            assertTrue((i > land && i < landEnd || i > skip && i < skipEnd || i > handoffs && i < handoffsEnd)
                            && late.startsWith("PlayerTickOrder.WAIT_NANOS", i),
                    "no wait between a player's early half and its late turn (only Main's landing is bounded)");
            refs++;
        }
        assertEquals(6, refs,
                "the landing's bound: the cut-turn handoff, the skipped turns, the skip handoffs, the owed bodies,"
                        + " and the routed drains of the last two within it (FIX11 c5)");
        assertEquals(2, closedRefs, "the closed-turn wait: its lag rule and its bound");
        assertEquals(1, stopRefs, "the stop landing: its bound");
        assertEquals(1, frozenRefs, "the frozen landing: its bound");
        int skipCall = late.indexOf("waitForSkippedTurns(skipped, skippedVenues, t);");
        assertTrue(skip > 0 && skipCall > land && skipCall < landEnd
                        && late.indexOf("waitForSkippedTurns(", skipCall + 1) == skip + "private static void ".length(),
                "Main waits for a skipped turn only inside its landing");
        int posting = late.indexOf("landSkipHandoffs(server, t, true)", land);
        int queued = late.indexOf("landSkipHandoffs(server, t, false)", land);
        int landedLoop = late.indexOf("java.util.ArrayList<PlayerState> landed = null;", land);
        assertTrue(handoffs > landEnd && posting > land && posting < skipCall && queued > skipCall
                        && queued < landedLoop && landedLoop < landEnd,
                "a handoff that posts the skipped turn's body lands before the skip wait, one that a queued "
                        + "listener tick waits behind after it, both before the bodies land");
        assertTrue(late.contains("state.owedMainEntityOrdinals > 0 && state.lastEntityOrdinalL == t"),
                "a handoff skip queues behind an entity body of the tick that is already pending");
        String run = Files.readString(Path.of(
                "src/main/java/com/axalotl/fabrolia/common/regions/CommandState.java"));
        assertTrue(run.contains("PlayerTickOrder.commandBlockScan(level, pos, state)")
                        && run.contains("PlayerTickOrder.noteObserver(d.owner, (scan & PlayerTickOrder.SCAN_MOVES) != 0);"),
                "a command-block run that can observe (its command or its chain's) makes an observer");
        String blockRun = Files.readString(Path.of(
                "src/main/java/com/axalotl/fabrolia/common/mixin/orderid/CommandBlockRunMixin.java"));
        assertTrue(blockRun.contains("}, level, pos, state);"), "the block run passes its block to the observer test");
        String routed = Files.readString(Path.of(
                "src/main/java/com/axalotl/fabrolia/common/regions/IslandCommands.java"));
        int park = routed.indexOf("private static boolean routeAndPark(");
        int note = routed.indexOf("PlayerTickOrder.noteRouted(owner, inv);", park);
        int lease = routed.indexOf("PlayerTickOrder.mustWaitForPlayers(inv, IslandClock.contextTime())", park);
        int submit = routed.indexOf("submitToLease(lease, owner, inv, body, lane, locks);", park);
        assertTrue(note > park && lease > note && submit > lease,
                "a routed body that can observe a player makes an observer and takes no lease while players are behind");
        int drain = routed.indexOf("private static void fabrolia$drainRoutedBatchEntered(boolean mayLease)");
        int defer = routed.indexOf("PlayerTickOrder.deferRouted(next.inv(), next.ownerTime(), deferNow)", drain);
        int fence = routed.indexOf("boolean took = acquireRoutedFence(Long.MAX_VALUE);", drain);
        assertTrue(defer > drain && fence > defer, "deferred bodies stay queued before the batch fence");
        assertTrue(unit.indexOf("PlayerTickOrder.afterPlayersLate(island);")
                        > unit.indexOf("AsyncIslandPlayerTicks.runLate(island);"),
                "the players' doTick is published after their late turn");
        String head = Files.readString(Path.of(
                "src/main/java/com/axalotl/fabrolia/common/regions/IslandFunctionHead.java"));
        // The observer note sits on the escalation path: after the no-escalation return and
        // before the fenced Main remainder.
        int esc = head.indexOf("if (esc == null || esc == Escalation.STALE)");
        int noEscReturn = head.indexOf("return;", esc);
        int observer = head.indexOf("PlayerTickOrder.noteObserver(island);", esc);
        int fenced = head.indexOf("IslandCommands.routeFencedIslandBody(rs, island, \"function head from \"", esc);
        assertTrue(esc > 0 && noEscReturn > esc && observer > noEscReturn && fenced > observer,
                "an escalated function pass makes an observer");
        String order2 = Files.readString(Path.of(
                "src/main/java/com/axalotl/fabrolia/common/regions/PlayerTickOrder.java"));
        assertTrue(order2.contains("boolean sameOrEarlier = observer || island.globalSprintRequest != null;")
                        && order2.contains("if (!pending(island, l, System.nanoTime(), sameOrEarlier, false)) return true;"),
                "an observer parks only for observers of the same or an earlier level, other islands for all");
        // FIX11 26.4 (item 2): the park ends (counted apart, not a timeout) when its island has no player left.
        int noPlayer = order2.indexOf("if (!hasPlayers(island)) {");
        assertTrue(noPlayer > order2.indexOf("if (!pending(island, l, System.nanoTime(), sameOrEarlier, false)) return true;")
                        && order2.indexOf("noPlayers[0] = true;", noPlayer) > noPlayer
                        && order2.contains("if (outcome == IslandCommands.UnitPark.DONE && noPlayers[0]) PARK_NO_PLAYERS.increment();"),
                "a park with no player left ends and is counted as its own exit");
        String commands = Files.readString(Path.of(
                "src/main/java/com/axalotl/fabrolia/common/regions/IslandCommands.java"));
        int unitPark = commands.indexOf("boolean yieldToMainClaim, boolean[] mainClaimSeen, ParkStalls stalls) {");
        int unitParkEnd = commands.indexOf("private static boolean commandWaiterParkedForGlobalFence(", unitPark);
        String parkBody = commands.substring(unitPark, unitParkEnd);
        assertTrue(parkBody.contains("if (now - due > 0")
                        && parkBody.contains("frameNanos[0] += frame;")
                        && parkBody.contains("due += frame;"),
                "the player park's bound is its own time outside global-fence frames");
        // FIX11 26.4 (item 2): a stall of the parked thread moves the deadline before it is checked; the
        // hard cap is checked first; a frame is no stall.
        int read = parkBody.indexOf("due = stalls.read(now, due);");
        int cap = parkBody.indexOf("if (stalls.capPassed(now)) return UnitPark.TIMEOUT;");
        assertTrue(read > 0 && cap > read && parkBody.indexOf("if (now - due > 0") > cap
                        && parkBody.indexOf("stalls.frame(frame, System.nanoTime());") > parkBody.indexOf("due += frame;"),
                "the player park excludes its own stalls, up to the hard cap");
        String quiesce = Files.readString(Path.of(
                "src/main/java/com/axalotl/fabrolia/common/regions/RegionizedServer.java"));
        int q = quiesce.indexOf("private boolean quiesceAllIslandsInner(Object receipt)");
        // The park is read through a copper container window (PIsland.playerOrderPark): the parked
        // island is the one waited for, also when the claim Main wants is its window's.
        int parkedBranch = quiesce.indexOf("if (orderPark != null) {", q);
        assertTrue(quiesce.indexOf("IslandRegistry.PIsland orderPark = p.playerOrderPark();", q) > q
                && quiesce.indexOf("IslandRegistry.PIsland orderPark = p.playerOrderPark();", q) < parkedBranch);
        assertTrue(q > 0 && parkedBranch > q
                        && quiesce.indexOf("clearAllIslandClaimIntents(intentIslands, null);", parkedBranch)
                        < quiesce.indexOf("PlayerTickOrder.awaitParkForMain(orderPark, true);", parkedBranch)
                        && quiesce.indexOf("PlayerTickOrder.awaitParkForMain(orderPark, true);", parkedBranch)
                        < quiesce.indexOf("continue retry;", parkedBranch),
                "the per-level quiesce withdraws its intents while an island is parked for the player order");
        String scheduler = Files.readString(Path.of(
                "src/main/java/com/axalotl/fabrolia/common/regions/RegionScheduler.java"));
        int w = scheduler.indexOf("private void waitForRemaining(boolean heal)");
        int wParked = scheduler.indexOf("parked = owner.playerOrderPark();", w);
        assertTrue(w > 0 && wParked > w
                        && scheduler.indexOf("owner.withdrawClaimInterest();", wParked)
                        < scheduler.indexOf("PlayerTickOrder.awaitParkForMain(parked, false);", wParked),
                "the bucket drain withdraws its interest while an island is parked for the player order");
    }

    /** A golem's chests in another island: its commands of the tick come before the players of this one. */
    @Test
    void aCopperWindowLeavesAnObserverItsTickFirst() throws Exception {
        IslandRegistry.PIsland players = island(1, 99);
        IslandRegistry.PIsland observer = island(2, 99);
        PlayerTickOrder.noteObserver(observer);
        assertTrue(takes(players, observer), "no player waits for its commands");
        addPlayer(players);
        assertFalse(takes(players, observer), "the commands of tick 100 come first");
        observer.logicalTick = 100;
        assertTrue(takes(players, observer), "they ran");
        observer.logicalTick = 96;
        assertTrue(takes(players, observer), "a lagging observer is not waited for");
    }

    @Test
    void ofTwoObserversThatReachIntoEachOtherOneGoesFirst() throws Exception {
        IslandRegistry.PIsland one = island(1, 99);
        IslandRegistry.PIsland two = island(2, 99);
        addPlayer(one);
        addPlayer(two);
        PlayerTickOrder.noteObserver(one);
        PlayerTickOrder.noteObserver(two);
        assertTrue(takes(one, two));
        assertFalse(takes(two, one));
    }

    @Test
    void playersDoNotWaitForAnIslandThatTheirOwnUnitHolds() throws Exception {
        IslandRegistry.PIsland players = island(1, 99);
        IslandRegistry.PIsland observer = island(2, 99);
        assertTrue(players.tryClaimAutonomousWork());
        players.noteClaim("test");
        try (var window = new CopperIslandClaims.Window(players, false)) {
            assertTrue(window.test(observer));
            addPlayer(players);
            PlayerTickOrder.noteObserver(observer);
            long now = observer.commandRunNanos + MS;
            assertFalse(PlayerTickOrder.pending(players, 100, now, false, false),
                    "it cannot run its tick before this unit ends");
            window.close();
            assertTrue(PlayerTickOrder.pending(players, 100, now, false, false));
        } finally {
            players.clearClaim();
            players.unitClaim.set(false);
        }
    }

    private static boolean takes(IslandRegistry.PIsland source, IslandRegistry.PIsland owner) {
        try (var window = new CopperIslandClaims.Window(source, false)) {
            return window.test(owner);
        }
    }

    @Test
    void mainFollowsThePlayerParkBehindACopperReservationOnlyWhileItIsHeld() {
        var source = island(1, 10);
        var chest = island(2, 10);
        chest.containerClaimSource = source;
        assertNull(chest.playerOrderPark());
        source.playerOrderParked = true;
        assertSame(source, source.playerOrderPark());
        assertSame(source, chest.playerOrderPark());
        source.playerOrderParked = false;
        assertNull(chest.playerOrderPark());
        chest.containerClaimSource = null;
        source.playerOrderParked = true;
        assertNull(chest.playerOrderPark());
    }
}
