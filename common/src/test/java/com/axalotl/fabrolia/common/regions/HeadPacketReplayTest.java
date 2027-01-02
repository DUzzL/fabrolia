package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.regions.AsyncIslandPlayerTicks.InboundPacket;
import com.axalotl.fabrolia.common.regions.IslandPlayerTurnSession.OwnerStamp;
import com.axalotl.fabrolia.common.regions.IslandPlayerTurnSession.Phase;
import com.axalotl.fabrolia.common.regions.IslandPlayerTurnSession.PlayerKind;
import com.axalotl.fabrolia.common.regions.NestedMainCommandTaskTest.Fixture;
import com.axalotl.fabrolia.common.regions.NestedMainCommandTaskTest.InProcess;
import com.axalotl.fabrolia.common.regions.NestedMainCommandTaskTest.TestListener;
import com.axalotl.fabrolia.common.regions.NestedMainCommandTaskTest.TestPlayer;
import com.axalotl.fabrolia.common.regions.RegionalPlayerEntityTicksV2.LifecycleMutationKind;
import com.axalotl.fabrolia.common.testsupport.TestSources;
import it.unimi.dsi.fastutil.shorts.ShortSet;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ServerGamePacketListener;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerTickRateManager;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.Isolated;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.allocate;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.set;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Vanilla handles all queued packets before the server tick. An island replays its players' packets at
 * the head of its unit, so a thrown item or a pulled lever takes part in the tick the packet came for.
 */
@Isolated
@Timeout(20)
final class HeadPacketReplayTest {
    private static final long FINISHED = 40L;

    @BeforeAll
    static void bootstrapMinecraft() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    @Test
    void aMainPacketBetweenLinkedUnitsDoesNotMoveTheListenerAheadOfTheBody() throws Exception {
        var oldGrid = RegionScheduler.grid();
        AsyncIslandPlayerTicks.classifyAsRealPlayerForTest(TestPlayer.class);
        MainClock.publishForTest(FINISHED + 1L, 0L, 50_000_000L);
        try (Fixture f = new Fixture()) {
            f.withIngressMain(() -> {
                var server = f.level.getServer();
                set(MinecraftServer.class, server, "tickRateManager", new ServerTickRateManager(server));
                set(ServerLevel.class, f.level, "server", server);
                var regions = f.runtime.regionizer();
                set(RegionScheduler.class, null, "grid", regions.grid);
                regions.regionForGridKey(regions.grid.keyFor(0, 0)).domain = f.island.domain;
                var other = new IslandRegistry.PIsland(2L, FINISHED);
                long far = new ChunkPos(64, 0).pack();
                regions.regionForGridKey(regions.grid.keyFor(far)).domain = other.domain;
                f.a.containerMenu = allocate(ChestMenu.class);
                f.a.anchor = new PlayerRemoteState.MenuAnchor(f.a.containerMenu, null, f.level, far, true, true, false);
                RemoteLinks.keep(f.level, f.a.chunkPosition().pack(), f.level, far);
                assertTrue(f.island.tryClaimAutonomousWork() && RemoteLinks.admitsUnit(f.island));
                assertTrue(RemoteLinks.excludes(f.island, other));
                RemoteLinks.releaseUnit(f.island, true);
                assertFalse(RemoteLinks.excludes(f.island, other), "prediction alone is not a storage grant");

                // A chat ACK has left the listener in MAIN with no work ahead of this connection tick.
                assertEquals(Phase.MAIN, f.a.state.session.phase());
                List<String> ran = new ArrayList<>();
                AsyncIslandPlayerTicks.runMainListenerTick(f.a.connection, () -> ran.add("listener"));
                assertEquals(List.of(), ran, "the listener must wait for the next island body");
                assertEquals(FINISHED + 1L, f.a.state.connSkippedL);
            });
        } finally {
            RemoteLinks.clear();
            set(RegionScheduler.class, null, "grid", oldGrid);
            MainClock.resetForTest();
            AsyncIslandPlayerTicks.classifyAsRealPlayerForTest(null);
        }
    }

    @Test
    void packetsOfAllPlayersRunInTheirOrderOfArrivalOnTheClockOfTheTickBefore() throws Exception {
        atHead((f, unit) -> {
            List<String> effects = new ArrayList<>();
            List<Long> times = new ArrayList<>();
            for (String name : List.of("a1", "b1", "a2", "a3", "b2")) {
                offer(f, name.startsWith("a") ? f.a : f.b, () -> {
                    effects.add(name);
                    times.add(IslandClock.gameTime());
                    assertEquals(FINISHED + 1L, IslandClock.contextTime(), "the unit itself is one tick on");
                    assertEquals(1L, IslandClock.beforeTick());
                });
            }

            unit.head();

            assertEquals(List.of("a1", "b1", "a2", "a3", "b2"), effects);
            assertEquals(List.of(FINISHED, FINISHED, FINISHED, FINISHED, FINISHED), times);
            assertEquals(FINISHED + 1L, IslandClock.gameTime(), "the tick itself has the new time");
            assertEquals(0L, IslandClock.beforeTick());
            for (TestPlayer player : List.of(f.a, f.b)) {
                assertEquals(Phase.ISLAND_READY, player.state.session.phase());
                assertFalse(player.state.session.accountsFor(unit.entityToken()), "the entity body is still to come");
            }
        });
    }

    /** Movement is the bulk of all packets, and the rule for a step out of the island must not catch it. */
    @Test
    void aStepInsideTheIslandRunsAndAStepOutOfItWaitsWithAllThatFollows() throws Exception {
        atHead((f, unit) -> {
            List<String> effects = new ArrayList<>();
            offer(f, f.a, new Step(5.0, () -> effects.add("step")));
            offer(f, f.a, new Step(1000.0, () -> effects.add("step out")));
            offer(f, f.a, () -> effects.add("after"));
            offer(f, f.b, () -> effects.add("b"));

            unit.head();

            assertEquals(List.of("step", "b"), effects);
            var kept = f.a.state;
            assertEquals(Phase.ISLAND_READY, kept.session.phase(), "the entity turn hands the step to Main");
            assertNull(kept.mainInteractionPacket);
            assertFalse(kept.lifecycleInvalidated);
            var turn = kept.session.tryReserveEarly(kept.headOwner, unit.entityToken(), kept.headCutoff).orElseThrow();
            assertEquals(2, kept.session.takeIslandHeadPackets(turn).orElseThrow().size());
        });
    }

    @Test
    void whatArrivesAfterTheCutWaitsForTheNextUnitEvenWhenThisOneIsHeld() throws Exception {
        atHead((f, unit) -> {
            List<String> effects = new ArrayList<>();
            offer(f, f.a, () -> {
                effects.add("first");
                offer(f, f.a, () -> effects.add("late"));
                offer(f, f.b, () -> effects.add("late b"));
            });

            unit.head();
            assertEquals(List.of("first"), effects);
            unit.head();
            assertEquals(List.of("first"), effects, "a held unit is the same tick when it comes back");
            assertTrue(Long.compareUnsigned(f.a.state.headCutoff, f.a.state.session.lastPacketSequence()) < 0,
                    "the player's entity turn of this unit leaves it as well");

            unit.next();
            unit.head();
            assertEquals(List.of("first", "late", "late b"), effects);
        });
    }

    @Test
    void aPacketForMainThatArrivesDuringATurnStartsItsHandoffWhenTheTurnEnds() throws Exception {
        atHead((f, unit) -> {
            List<String> effects = new ArrayList<>();
            offer(f, f.a, () -> {
                effects.add("first");
                enqueueForMain(f, f.a);
            });
            offer(f, f.a, () -> effects.add("second"));
            offer(f, f.b, () -> effects.add("b"));

            unit.head();

            assertEquals(List.of("first", "b"), effects, "the rest goes to Main in front of the packet for Main");
            assertEquals(Phase.MAIN_HANDOFF, f.a.state.session.phase());
            assertTrue(f.a.state.session.hasQueuedPackets());
            assertFalse(f.a.state.session.accountsFor(unit.entityToken()), "the entity phase still owes Main the body");
        });
    }

    @Test
    void aHeadClickSendsBlockAndBlockEntityUpdatesBeforeHandingOffToMain() throws Exception {
        atHead((f, unit) -> {
            BlockPos doorTop = new BlockPos(2, -59, 0);
            BlockPos campfirePos = new BlockPos(2, -60, 0);
            List<String> wire = new ArrayList<>();
            var chunks = allocate(ServerChunkCache.class);
            var map = allocate(BroadcastChunkMap.class);
            var holder = allocate(BroadcastHolder.class);
            holder.wire = wire;
            map.holder = holder;
            set(ServerChunkCache.class, chunks, "chunkMap", map);
            f.level.chunkSource = chunks;
            f.level.blockState = pos -> pos.equals(campfirePos)
                    ? Blocks.CAMPFIRE.defaultBlockState()
                    : Blocks.OAK_DOOR.defaultBlockState();
            ((TestListener) f.a.connection).onSend = packet -> {
                if (packet instanceof ClientboundBlockUpdatePacket update) {
                    wire.add("block:" + update.getPos());
                }
            };

            offer(f, f.a, () -> {
                AsyncIslandPlayerTicks.recordPredictedBlockChange(doorTop);
                AsyncIslandPlayerTicks.recordPredictedBlockChange(campfirePos);
                // A MAIN_FIFO packet (chat / pick-block) arrives behind the click and hands off to Main.
                enqueueForMain(f, f.a);
            });

            unit.head();

            assertEquals(Phase.MAIN_HANDOFF, f.a.state.session.phase());
            assertTrue(f.a.state.predictedBlockChanges.isEmpty(),
                    "all recorded blocks must be flushed before returning to ISLAND_READY or handing off");
            assertEquals(List.of("block:" + doorTop, "block:" + campfirePos, "be:" + campfirePos + ":1"), wire,
                    "secondary block updates and block-entity packets must leave before Main can send the ACK");
        });
    }

    private static final class BroadcastChunkMap extends ChunkMap {
        ChunkHolder holder;
        private BroadcastChunkMap() { super(null, null, null, null, null, null, null, null, null, null, 0, false); }
        @Override protected ChunkHolder getVisibleChunkIfPresent(long key) { return holder; }
    }

    private static final class BroadcastHolder extends ChunkHolder implements MainPacketBlockCorrections.Holder {
        List<String> wire;
        private BroadcastHolder() { super(null, 0, null, null, null, null); }
        @Override public boolean fabrolia$takePacketChange(BlockPos pos, ShortSet generation) { return true; }
        @Override public void fabrolia$broadcastBlockEntity(List<ServerPlayer> viewers, Level level, BlockPos pos) {
            wire.add("be:" + pos + ":" + viewers.size());
        }
    }

    /** A mount or a death in a packet: Main gets the body of this tick, and the entity phase must not add one. */
    @Test
    void aLifecycleChangeInAPacketHandsTheTickOverOnce() throws Exception {
        atHead((f, unit) -> {
            List<String> effects = new ArrayList<>();
            offer(f, f.a, () -> {
                effects.add("mount");
                AsyncIslandPlayerTicks.invalidateForLifecycleMutation(f.a, LifecycleMutationKind.SOFT_HANDOFF);
                f.a.fabrolia$bumpPlayerLifecycleEpoch();
            });
            offer(f, f.a, () -> effects.add("second"));

            unit.head();

            var state = f.a.state;
            assertEquals(List.of("mount"), effects);
            assertEquals(Phase.MAIN_HANDOFF, state.session.phase());
            assertTrue(state.fallbackEntityAfterHandoff, "Main owes the body");
            assertEquals(FINISHED + 1L, state.cutTurnL);

            unit.entityPhase();
            var region = f.runtime.regionizer().regionForGridKey(f.runtime.regionizer().grid.keyFor(0, 0));
            region.domain = f.island.domain;
            assertTrue(AsyncIslandPlayerTicks.tryRunEarly(region, f.a));
            assertEquals(0, state.owedMainEntityOrdinals, "no second body");
            // Main runs the owed body while the fixture closes; a removed player's is an empty one.
            set(Entity.class, f.a, "removalReason", Entity.RemovalReason.KILLED);
        });
    }

    /** NeoForge's EntityTickEvent.Pre, or a hook in tickNonPassenger: vanilla leaves out this one entity tick. */
    @Test
    void aPlayerWhoseEntityTickAModCancelsKeepsItsListenerTick() throws Exception {
        atHead((f, unit) -> {
            f.level.entityBody = e -> {};
            runEntityTurn(f, f.a, unit.entityToken());
            assertEquals(Phase.EARLY_DONE, f.a.state.session.phase());
            assertNotNull(f.a.state.pendingRealLate, "the doTick still comes at the end of the unit");
            assertNull(RegionScheduler.workerFailureOrNull());
            f.a.state.pendingRealLate = null;
            f.island.pendingPlayerLate.clear();
        });
    }

    /**
     * Main's connection tick has left the player's doTick to the island when a packet of that tick (a mount,
     * an attack on another player, a step over the border) ends the turn. Main then owes both halves.
     */
    @Test
    void theDoTickMainLeftToTheIslandFollowsTheOwedBodyOfACutTurn() throws Exception {
        long byVehicle = AsyncIslandPlayerTicks.CUT_TURNS_TICKED_BY_VEHICLE.sum();
        assertEquals(List.of("cut", "doTick"), cutAfterTheConnectionTick(player -> {}));
        assertEquals(byVehicle, AsyncIslandPlayerTicks.CUT_TURNS_TICKED_BY_VEHICLE.sum(), "Main runs the body");
    }

    /** The vehicle ticks after the packet that mounts the player, in the same unit, with its passenger. */
    @Test
    void aVehicleThatHasTickedThePlayerLeavesOnlyTheDoTick() throws Exception {
        long byVehicle = AsyncIslandPlayerTicks.CUT_TURNS_TICKED_BY_VEHICLE.sum();
        assertEquals(List.of("cut", "doTick"), cutAfterTheConnectionTick(player -> player.tickCount++));
        assertEquals(byVehicle + 1L, AsyncIslandPlayerTicks.CUT_TURNS_TICKED_BY_VEHICLE.sum());
    }

    /**
     * The island lags one tick behind Main, and its next unit comes to the player before Main has taken over the
     * turn that a packet cut: both ticks are due, and the body of the later one is no vehicle's.
     */
    @Test
    void aCutTurnKeepsItsBodyWhenTheNextUnitComesBeforeMainDoes() throws Exception {
        long byVehicle = AsyncIslandPlayerTicks.CUT_TURNS_TICKED_BY_VEHICLE.sum();
        List<String> ran = java.util.Collections.synchronizedList(new ArrayList<>());
        MainClock.publishForTest(FINISHED + 2L, 0L, 50_000_000L);
        try {
            atHead((f, unit) -> {
                f.level.entityBody = e -> ran.add("body " + ++e.tickCount);
                offer(f, f.a, () -> {
                    ran.add("cut");
                    AsyncIslandPlayerTicks.invalidateForLifecycleMutation(f.a, LifecycleMutationKind.SOFT_HANDOFF);
                    f.a.fabrolia$bumpPlayerLifecycleEpoch();
                });
                var region = f.runtime.regionizer().regionForGridKey(f.runtime.regionizer().grid.keyFor(0, 0));
                region.domain = f.island.domain;
                unit.head();
                unit.entityPhase();
                assertTrue(AsyncIslandPlayerTicks.tryRunEarly(region, f.a));
                assertEquals(0, f.a.state.owedMainEntityOrdinals, "Main brings the body of this tick");
                // A mod's packet handler has moved the player, and the island there comes to it in the same tick.
                var elsewhere = AsyncIslandPlayerTicks.class.getDeclaredMethod("markMainFallback",
                        net.minecraft.server.level.ServerPlayer.class, boolean.class, String.class);
                elsewhere.setAccessible(true);
                assertTrue((boolean) elsewhere.invoke(null, f.a, true, "test"));
                assertEquals(0, f.a.state.owedMainEntityOrdinals);
                f.island.logicalTick++;
                f.island.domain.unitGameTime++;
                unit.head();
                unit.entityPhase();
                assertTrue(AsyncIslandPlayerTicks.tryRunEarly(region, f.a));
                assertEquals(1, f.a.state.owedMainEntityOrdinals, "that of the next tick waits already");
            });
        } finally {
            MainClock.resetForTest();
        }
        assertEquals(List.of("cut", "body 1", "body 2"), ran);
        assertEquals(byVehicle, AsyncIslandPlayerTicks.CUT_TURNS_TICKED_BY_VEHICLE.sum());
    }

    /**
     * The island lags. A teleport came to the player on Main, which ran the tick the player still had to get, or
     * the player comes from an island that is ahead: this one comes to ticks the player has had.
     */
    @Test
    void anIslandThatLagsLeavesOutTheTicksAPlayerHasHad() throws Exception {
        assertEquals(2, unitsLeftOut(FINISHED + 3L, state -> state.lastEntityOrdinalL = FINISHED + 2L));
        assertEquals(3, unitsLeftOut(FINISHED + 3L, state -> state.lastIslandTurnL = FINISHED + 3L));
        assertEquals(0, unitsLeftOut(FINISHED + 3L, state -> state.lastIslandTurnL = FINISHED));
        assertEquals(0, unitsLeftOut(FINISHED + 3L, state -> state.lastIslandTurnL = FINISHED + 4L),
                "an island in a sprint was ahead of Main");
        assertEquals(0, unitsLeftOut(FINISHED + 1L + MainClock.OVERLOAD_LAG,
                state -> state.lastIslandTurnL = FINISHED + 2L), "no standstill on an overloaded island");
    }

    /** The units that pass until the player gets a turn, whose packet waits for it. Main is at tick {@code main}. */
    private static int unitsLeftOut(long main, java.util.function.Consumer<AsyncIslandPlayerTicks.PlayerState> had)
            throws Exception {
        int[] units = {0};
        List<String> ran = java.util.Collections.synchronizedList(new ArrayList<>());
        MainClock.publishForTest(main, 0L, 50_000_000L);
        try {
            atHead((f, unit) -> {
                f.level.entityBody = e -> ran.add("body");
                had.accept(f.a.state);
                offer(f, f.a, () -> ran.add("packet"));
                var region = f.runtime.regionizer().regionForGridKey(f.runtime.regionizer().grid.keyFor(0, 0));
                region.domain = f.island.domain;
                while (true) {
                    unit.head();
                    f.island.domain.epoch++;
                    assertTrue(AsyncIslandPlayerTicks.tryRunEarly(region, f.a));
                    // The fixture's players have no tracker, so a turn is Main's.
                    if (f.a.state.owedMainEntityOrdinals != 0) break;
                    assertEquals(List.of(), ran, "the packet waits for the player's next tick");
                    assertTrue(++units[0] < 10);
                    f.island.logicalTick++;
                    f.island.domain.unitGameTime++;
                }
                assertEquals(List.of("packet"), ran);
            });
        } finally {
            MainClock.resetForTest();
        }
        assertEquals(List.of("packet", "body"), ran);
        return units[0];
    }

    /**
     * A player mounts on an island that lags two ticks. Main's connection ticks of these ticks are over, and they
     * had left the doTicks to the island; the bodies now come with the vehicle.
     */
    @Test
    void theDoTicksLeftToALaggingIslandFollowTheBodiesOfTheVehicle() throws Exception {
        List<String> ran = java.util.Collections.synchronizedList(new ArrayList<>());
        try {
            atHead(f -> {
                for (long t = FINISHED + 1L; t <= FINISHED + 3L; t++) connectionTick(f, t, ran);
                assertEquals(List.of(), ran, "Main leaves the doTicks to the island");
            }, (f, unit) -> {
                offer(f, f.a, () -> {
                    ran.add("mount");
                    AsyncIslandPlayerTicks.invalidateForLifecycleMutation(f.a, LifecycleMutationKind.SOFT_HANDOFF);
                    f.a.fabrolia$bumpPlayerLifecycleEpoch();
                });
                unit.head();
            }, f -> {
                for (long l = FINISHED + 1L; l <= FINISHED + 5L; l++) {
                    if (l > FINISHED + 3L) connectionTick(f, l, ran);
                    IslandClock.callWithRoutedOwnerTime(l, () -> {
                        AsyncIslandPlayerTicks.noteMainEntityBody(f.a);
                        f.a.tickCount++;
                        return ran.add("body");
                    });
                    if (l == FINISHED + 1L) {
                        assertTrue(f.a.state.mainIngress.isEmpty(), "the owed body of the cut turn goes first");
                    } else {
                        assertTrue(AsyncIslandPlayerTicks.mainRanListenerAheadLocked(f.a.state, l),
                                "the island leaves it out when its own pass still comes to the player");
                    }
                    do {
                        f.runAll(List.of());
                    } while (RegionScheduler.drainReadyMainSyncTicks());
                }
            });
        } finally {
            MainClock.resetForTest();
        }
        assertEquals(List.of("mount", "body", "doTick", "body", "doTick", "body", "doTick",
                "doTick", "body", "doTick", "body"), ran, "from then on Main's connection tick brings it");
    }

    /** Main's connection tick of {@code t} comes to the player. */
    private static void connectionTick(Fixture f, long t, List<String> ran) {
        MainClock.publishForTest(t, 0L, 50_000_000L);
        AsyncIslandPlayerTicks.runMainListenerTick(f.a.connection, () -> ran.add("doTick"));
    }

    /** What runs for a player whose turn a packet ends after Main's connection tick met it on its island. */
    private static List<String> cutAfterTheConnectionTick(java.util.function.Consumer<TestPlayer> afterTheCut)
            throws Exception {
        List<String> ran = java.util.Collections.synchronizedList(new ArrayList<>());
        long queued = AsyncIslandPlayerTicks.ISLAND_LISTENERS_QUEUED.sum();
        MainClock.publishForTest(FINISHED + 1L, 0L, 50_000_000L);
        try {
            atHead(f -> {
                AsyncIslandPlayerTicks.runMainListenerTick(f.a.connection, () -> {
                    assertEquals(0, f.a.state.owedMainEntityOrdinals, "the body comes first");
                    ran.add("doTick");
                });
                assertEquals(List.of(), ran, "Main leaves the doTick to the island");
            }, (f, unit) -> {
                offer(f, f.a, () -> {
                    ran.add("cut");
                    AsyncIslandPlayerTicks.invalidateForLifecycleMutation(f.a, LifecycleMutationKind.SOFT_HANDOFF);
                    f.a.fabrolia$bumpPlayerLifecycleEpoch();
                });
                unit.head();
                afterTheCut.accept(f.a);
                // A removed player's body is an empty one; the fixture's cannot tick.
                set(Entity.class, f.a, "removalReason", Entity.RemovalReason.KILLED);
            });
        } finally {
            MainClock.resetForTest();
        }
        assertEquals(queued + 1L, AsyncIslandPlayerTicks.ISLAND_LISTENERS_QUEUED.sum());
        return ran;
    }

    @Test
    void theUnitHeadReplaysThemBetweenArrivalsAndFunctionsOutsideHandlingTick() throws Exception {
        String unit = TestSources.fabroliaSourceOrThrow("common/regions/IslandTickUnit.java");
        int arrivals = unit.indexOf("CrossDimArrivals.publishIsland(island);");
        int off = unit.indexOf("d.handlingTickPhase = false;", arrivals);
        int packets = unit.indexOf("AsyncIslandPlayerTicks.replayHeadPackets(rs, island);", off);
        int on = unit.indexOf("d.handlingTickPhase = true;", packets);
        int functions = unit.indexOf("IslandFunctionHead.runIslandHead(rs, island);", on);
        assertTrue(arrivals > 0 && off > arrivals && packets > off && on > packets && functions > on);
        assertTrue(unit.indexOf("IslandBlockEvents.beginUnitCapture(island);") < arrivals,
                "a piston that a packet starts belongs to this unit's block events");
    }

    /** The player's turn in the entity phase of the unit, after its admission. */
    private static void runEntityTurn(Fixture f, TestPlayer player, long token) throws Exception {
        var session = player.state.session;
        OwnerStamp owner = session.view().owner();
        var permit = session.tryReserveEarly(owner, token, IslandPlayerTurnSession.ALL_PACKETS).orElseThrow();
        Class<?> turn = Class.forName(AsyncIslandPlayerTicks.class.getName() + "$TurnContext");
        var create = turn.getDeclaredConstructors()[0];
        create.setAccessible(true);
        var run = AsyncIslandPlayerTicks.class.getDeclaredMethod("runReservedTurn", turn, RegionizedServer.class);
        run.setAccessible(true);
        run.invoke(null, create.newInstance(player.state, player, f.island, owner, permit, false), f.runtime);
    }

    private interface Body { void run(Fixture f, Unit unit) throws Exception; }

    private interface MainStep { void run(Fixture f) throws Exception; }

    private static void atHead(Body body) throws Exception {
        atHead(f -> {}, body);
    }

    private static void atHead(MainStep before, Body body) throws Exception {
        atHead(before, body, f -> {});
    }

    /**
     * The two players rest on the island, whose unit of the tick after {@link #FINISHED} runs {@code body}.
     * Main runs {@code before} ahead of it, {@code after} behind it, and what the unit leaves to it while the
     * fixture closes.
     */
    private static void atHead(MainStep before, Body body, MainStep after) throws Exception {
        AsyncIslandPlayerTicks.classifyAsRealPlayerForTest(TestPlayer.class);
        try (Fixture f = new Fixture()) {
            MinecraftServer server = f.level.getServer();
            set(MinecraftServer.class, server, "tickRateManager", new ServerTickRateManager(server));
            set(ServerLevel.class, f.level, "server", server);
            f.withIngressMain(() -> {
                for (TestPlayer player : List.of(f.a, f.b)) {
                    var state = player.state;
                    assertTrue(state.session.attach(new OwnerStamp(player, player.connection, f.island, f.island.id,
                            f.island.gen, f.island.domain, player.lifecycle, 9L, PlayerKind.REAL)));
                    state.eligible = true;
                    state.listedIsland = f.island;
                    f.island.playerStates.add(state);
                }
                f.island.logicalTick = FINISHED;
                f.island.domain.unitGameTime = FINISHED + 1L;
                before.run(f);
                CompletableFuture<Void> done = new CompletableFuture<>();
                assertTrue(f.pool.enqueueGlobal(() -> {
                    var worker = (RegionWorkerThread) Thread.currentThread();
                    try {
                        assertTrue(f.island.tryClaimAutonomousWork());
                        f.island.noteClaim("head-packets");
                        worker.currentDomain = f.island.domain;
                        try {
                            body.run(f, new Unit(f));
                        } finally {
                            worker.currentDomain = null;
                            f.island.clearClaim();
                            f.island.unitClaim.set(false);
                        }
                        done.complete(null);
                    } catch (Throwable failure) {
                        done.completeExceptionally(failure);
                    }
                }));
                done.get(10L, TimeUnit.SECONDS);
                after.run(f);
            });
        } finally {
            AsyncIslandPlayerTicks.classifyAsRealPlayerForTest(null);
        }
    }

    private record Unit(Fixture f) {
        void head() {
            AsyncIslandPlayerTicks.replayHeadPackets(f.runtime, f.island);
        }

        long entityToken() {
            return f.island.domain.nextTickToken();
        }

        void entityPhase() {
            f.island.domain.epoch++;
        }

        void next() {
            entityPhase();
            f.island.logicalTick++;
            f.island.domain.unitGameTime++;
        }
    }

    private static void offer(Fixture f, TestPlayer player, Runnable handler) {
        offer(player, new InboundPacket(new InProcess(handler), player.connection));
    }

    private static void offer(Fixture f, TestPlayer player, Step step) {
        offer(player, new InboundPacket(step, player.connection));
    }

    private static void offer(TestPlayer player, InboundPacket packet) {
        assertTrue(player.state.session.enqueuePacket(player.state.session.view().owner(), packet).isPresent());
    }

    private static void enqueueForMain(Fixture f, TestPlayer player) {
        try {
            f.enqueue(player, new InboundPacket(new InProcess(() -> {}), player.connection));
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    /** A movement packet whose handler only reports. */
    private static final class Step extends ServerboundMovePlayerPacket.Pos implements InProcessListenerPacket {
        private final Runnable handler;

        Step(double x, Runnable handler) {
            super(x, 64.0, 5.0, true, false);
            this.handler = handler;
        }

        @Override public void handle(ServerGamePacketListener listener) { handler.run(); }
    }
}
