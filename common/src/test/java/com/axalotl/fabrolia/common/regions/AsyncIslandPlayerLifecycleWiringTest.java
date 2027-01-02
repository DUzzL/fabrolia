package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.api.utils.SyncItemPickup;
import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.mixin.network.PacketProcessorAccessor;
import com.axalotl.fabrolia.common.mixin.network.ServerCommonPacketListenerAccessor;
import com.axalotl.fabrolia.common.regions.AsyncIslandPlayerTicks.InboundPacket;
import com.axalotl.fabrolia.common.regions.IslandPlayerTurnSession.OwnerStamp;
import com.google.common.collect.ImmutableList;
import com.axalotl.fabrolia.common.config.FabroliaConfig;
import io.netty.channel.embedded.EmbeddedChannel;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.network.Connection;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.network.PacketProcessor;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.common.ServerboundKeepAlivePacket;
import net.minecraft.network.protocol.game.ServerboundAcceptTeleportationPacket;
import net.minecraft.network.protocol.game.ServerboundAttackPacket;
import net.minecraft.network.protocol.game.ServerboundChatCommandPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.TickTask;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import com.axalotl.fabrolia.common.testsupport.TestSources;

import static org.junit.jupiter.api.Assertions.*;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.unsafe;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.get;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.set;

/** Exercises lifecycle authority against real region claims and session transitions. */
@Isolated
@Timeout(20)
final class AsyncIslandPlayerLifecycleWiringTest {
    @BeforeAll
    static void bootstrapMinecraft() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    @Test
    void neighborDeathIsAuthorizedWithoutDiscardingItsOwedLateTurn() throws Exception {
        try (Fixture f = new Fixture()) {
            f.onWorker(worker -> f.withClaim(worker, () -> {
                assertTrue(f.owns(), "a golem can hit a player across a cell edge before its early tick");
                var early = f.player.state.session.tryReserveEarly(f.owner, 1L).orElseThrow();
                assertFalse(f.owns(), "another executor owns the reserved packet/early prefix");
                assertTrue(f.player.state.session.enterIslandBody(early));
                assertFalse(f.owns(), "movement during another worker's early body is not authority");
                assertTrue(f.player.state.session.completeRealEarly(early));
                assertTrue(f.owns(), "EARLY_DONE is quiescent until the island entity barrier finishes");
                assertTrue(f.player.state.session.isAwaitingRealLate(early));
                assertTrue(f.player.state.session.beginRealLate(early));
                assertFalse(f.owns(), "another executor's late body remains exclusive");
                assertTrue(f.player.state.session.completeRealLate(early));
            }));
        }
    }

    /**
     * Production crash 2026-10-11 06:40: a piglin ticked by the serial island
     * entity pass killed an island player. After the queue-only join every
     * member region is done for the epoch, so the color-gate authority is
     * false; the exclusive phase scope must authorize the death instead.
     */
    @Test
    void serialIslandEntityPassAuthorizesAMobKillAfterTheQueueJoin() throws Exception {
        try (Fixture f = new Fixture()) {
            f.onWorker(worker -> f.withClaim(worker, () -> {
                f.source.doneEpoch = f.island.domain.epoch;
                assertFalse(f.owns(), "outside the serial pass a done region is no authority");

                f.island.domain.queueOnlyEntityEpoch = f.island.domain.epoch;
                f.island.domain.islandEntityQueueEpoch = f.island.domain.epoch;
                f.island.domain.islandEntityQueueBarrier = CompletableFuture.completedFuture(null);
                RegionWorkerThread self = (RegionWorkerThread) Thread.currentThread();
                Region claimed = self.currentRegion;
                self.currentRegion = null;
                try (IslandEntityPhaseScope serial = IslandEntityPhaseScope.enter(f.runtime, f.island)) {
                    serial.selectRegion(claimed);
                    assertTrue(f.owns(), "the exclusive serial pass owns its island's player lifecycle");
                } finally {
                    self.currentRegion = claimed;
                }
                assertFalse(f.owns(), "the authority ends with the serial pass");
            }));
        }
    }

    @Test
    void inactiveAsyncWorkerLeavesCreditsToTheNativeCaller() throws Exception {
        try (Fixture f = new Fixture()) {
            f.runtime.asyncActive = false;
            var credits = new java.util.concurrent.atomic.AtomicInteger();
            f.onWorker(worker -> assertFalse(
                    com.axalotl.fabrolia.common.parallelised.utils.PlayerDimensionTransition
                            .deferEndCredits(f.player, credits::incrementAndGet)));
            assertEquals(0, credits.get(), "declining ownership must not also execute the native callback");
        }
    }

    @Test
    void blockEntityCreditsContinuationWaitsForLateAndDropsDuplicateLifecycle() throws Exception {
        try (Fixture f = new Fixture()) {
            Object previousEnabled = get(RegionalPlayerEntityTicksV2.class, null, "enabled");
            Object previousMain = get(com.axalotl.fabrolia.common.ParallelProcessor.class,
                    null, "server");
            set(RegionalPlayerEntityTicksV2.class, null, "enabled", true);
            set(com.axalotl.fabrolia.common.ParallelProcessor.class,
                    null, "server", f.level.getServer());
            try {
                var effects = new java.util.ArrayList<String>();
                var early = f.player.state.session.tryReserveEarly(f.owner, 1L).orElseThrow();
                assertTrue(f.player.state.session.enterIslandBody(early));
                assertTrue(f.player.state.session.completeRealEarly(early));
                // Untransformed test players are subclasses. Substitute only the
                // captured Mixin lifecycle token; admission and Main replay are real.
                var constructor = AsyncIslandPacketContinuations.ContinuationOwner.class
                        .getDeclaredConstructor(ServerGamePacketListenerImpl.class, ServerPlayer.class,
                                AsyncIslandPlayerTicks.PlayerState.class, ServerLevel.class,
                                RegionizedServer.class, long.class);
                constructor.setAccessible(true);
                var continuation = constructor.newInstance(f.player.connection, f.player, f.player.state,
                        f.level, f.runtime, f.player.fabrolia$playerLifecycleEpoch());
                f.onWorker(worker -> {
                    worker.currentDomain = f.island.domain;
                    assertTrue(f.island.tryClaimAutonomousWork());
                    f.island.noteClaim("credits-block-entity-regression");
                    try {
                        assertTrue(f.owns());
                        assertFalse(AsyncIslandPlayerTicks.isIslandPlayerTickOf(f.player));
                        assertTrue(AsyncIslandPacketContinuations.enqueueMain(continuation, "End credits",
                                () -> AsyncIslandPlayerTicks.runFencedMainMutation("End credits", () -> {
                                    assertTrue(RegionalPlayerEntityTicksV2.isPhysicalServerThread(f.level.getServer()));
                                    assertTrue(IslandCommands.fenceWindowHeld());
                                    assertEquals(IslandPlayerTurnSession.Phase.MAIN,
                                            f.player.state.session.view().phase());
                                    effects.add("credits");
                                    f.player.fabrolia$bumpPlayerLifecycleEpoch();
                                })));
                        assertTrue(AsyncIslandPacketContinuations.enqueueMain(continuation, "End credits",
                                () -> fail("a duplicate source contact must not repeat native removal")));
                        assertEquals(java.util.List.of(), effects);
                        assertFalse(f.player.state.mainIngressScheduled);
                        assertTrue(f.player.state.session.isAwaitingRealLate(early));
                    } finally {
                        f.island.clearClaim();
                        f.island.unitClaim.set(false);
                    }
                });
                assertTrue(f.player.state.session.beginRealLate(early));
                effects.add("late");
                assertTrue(f.player.state.session.completeRealLate(early));
                var handoff = f.player.state.session.beginMainHandoff(f.owner).orElseThrow();
                assertTrue(f.player.state.session.completeMainHandoff(handoff).orElseThrow().isEmpty());
                assertTrue(f.player.state.session.finishMainHandoff(handoff));
                f.player.state.mainIngressScheduled = true;
                var drain = AsyncIslandPlayerTicks.class.getDeclaredMethod("drainMainIngress",
                        AsyncIslandPlayerTicks.PlayerState.class, ServerGamePacketListenerImpl.class);
                drain.setAccessible(true);
                drain.invoke(null, f.player.state, f.player.connection);
                assertEquals(java.util.List.of("late", "credits"), effects);
            } finally {
                set(com.axalotl.fabrolia.common.ParallelProcessor.class,
                        null, "server", previousMain);
                set(RegionalPlayerEntityTicksV2.class, null, "enabled", previousEnabled);
            }
        }
    }

    @Test
    void consecutiveOwnVenueMainHeadsShareOneIslandClaim() throws Exception {
        try (Fixture f = new Fixture()) {
            Object previousEnabled = get(RegionalPlayerEntityTicksV2.class, null, "enabled");
            Object previousMain = get(com.axalotl.fabrolia.common.ParallelProcessor.class,
                    null, "server");
            set(RegionalPlayerEntityTicksV2.class, null, "enabled", true);
            set(com.axalotl.fabrolia.common.ParallelProcessor.class,
                    null, "server", f.level.getServer());
            try {
                // A MAIN-phase player (riders never attach) with two deferred
                // listener ticks queued at its Main ingress boundary.
                var handoff = f.player.state.session.beginMainHandoff(f.owner).orElseThrow();
                assertTrue(f.player.state.session.completeMainHandoff(handoff).orElseThrow().isEmpty());
                assertTrue(f.player.state.session.finishMainHandoff(handoff));
                assertEquals(IslandPlayerTurnSession.Phase.MAIN, f.player.state.session.view().phase());
                var held = new java.util.ArrayList<Boolean>();
                Runnable listenerTick = () -> held.add(IslandCommands.mainHolds(f.island));
                synchronized (f.player.state) {
                    f.player.state.listenerGate = f.player.connection;
                    f.player.state.mainIngress.add(AsyncIslandPlayerTicks.InboundPacket.listenerTick(
                            f.player.connection, listenerTick));
                    f.player.state.mainIngress.add(AsyncIslandPlayerTicks.InboundPacket.listenerTick(
                            f.player.connection, listenerTick));
                    f.player.state.mainIngressScheduled = true;
                }
                long claimsBefore = IslandCommands.MAIN_CLAIMS.sum();

                var drain = AsyncIslandPlayerTicks.class.getDeclaredMethod("drainMainIngress",
                        AsyncIslandPlayerTicks.PlayerState.class, ServerGamePacketListenerImpl.class);
                drain.setAccessible(true);
                drain.invoke(null, f.player.state, f.player.connection);

                assertEquals(java.util.List.of(true, true), held,
                        "every listener tick still runs under the player's island claim");
                assertEquals(1L, IslandCommands.MAIN_CLAIMS.sum() - claimsBefore,
                        "consecutive heads of the same venue take that island claim once");
                assertFalse(IslandCommands.mainHolds(f.island), "the drain releases its venue claim");
                assertFalse(f.island.unitClaim.get());
                assertTrue(f.player.state.mainIngress.isEmpty());
                assertFalse(f.player.state.mainIngressScheduled);
            } finally {
                set(com.axalotl.fabrolia.common.ParallelProcessor.class,
                        null, "server", previousMain);
                set(RegionalPlayerEntityTicksV2.class, null, "enabled", previousEnabled);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void revokedDecisionCannotReplayAnIslandFifoOrStealARearmedDrain(boolean rearm)
            throws Exception {
        try (Fixture f = new Fixture()) {
            f.withIngressMain(() -> {
                var state = f.player.state;
                var listener = f.player.connection;
                assertTrue(f.finishSessionOnMain(f.owner).isEmpty());

                var first = new InboundPacket(new ServerboundKeepAlivePacket(11L), listener);
                var second = new InboundPacket(new ServerboundKeepAlivePacket(12L), listener);
                f.enqueueIngress(first);
                f.enqueueIngress(second);
                Runnable oldDecision = f.mainTasks.remove();
                var next = new OwnerStamp(f.player, listener, f.island, f.island.id, f.island.gen,
                        f.island.domain, f.player.fabrolia$playerLifecycleEpoch(), 2L,
                        IslandPlayerTurnSession.PlayerKind.REAL);
                synchronized (state) {
                    assertTrue(AsyncIslandPlayerTicks.mayTakeIngressTaskLocked(state, listener));
                    assertTrue(AsyncIslandPlayerTicks.islandOnlyIngressLocked(
                            state, listener, f.player, state.session.view()));
                    // Untransformed test players cannot pass the live venue classifier.
                    // Install its accepted owner, then use the real FIFO transfer.
                    assertTrue(state.session.attach(next));
                    f.ingressOperation("moveIslandPrefixToOwnerLocked", OwnerStamp.class, next);
                    assertTrue(state.mainIngress.isEmpty());
                }

                if (!rearm) oldDecision.run();
                var moved = f.finishSessionOnMain(next);
                assertEquals(2, moved.size());
                assertSame(first, moved.get(0));
                assertSame(second, moved.get(1));

                if (rearm) {
                    List<String> effects = new ArrayList<>();
                    f.enqueueIngress(InboundPacket.listenerTick(listener, () -> effects.add("successor")));
                    oldDecision.run();
                    assertTrue(effects.isEmpty(), "the old task cannot handle the successor's FIFO");
                    f.mainTasks.remove().run();
                    assertEquals(List.of("successor"), effects, "the successor still owns its body");
                }
            });
        }
    }

    @Test
    void islandPrefixNeedsTheExactReceiverAndNoMainWorkAnywhereInTheFifo() throws Exception {
        try (Fixture f = new Fixture()) {
            assertTrue(f.finishSessionOnMain(f.owner).isEmpty());
            var state = f.player.state;
            var listener = f.player.connection;
            var otherListener = (ServerGamePacketListenerImpl) unsafe()
                    .allocateInstance(ServerGamePacketListenerImpl.class);
            otherListener.player = f.player;
            var otherPlayer = (ServerPlayer) unsafe().allocateInstance(ServerPlayer.class);
            var command = (ServerboundChatCommandPacket) unsafe().allocateInstance(ServerboundChatCommandPacket.class);
            var attack = (ServerboundAttackPacket) unsafe().allocateInstance(ServerboundAttackPacket.class);
            synchronized (state) {
                state.listenerGate = listener;
                state.mainIngress.addLast(new InboundPacket(new ServerboundKeepAlivePacket(1L), listener));
                assertTrue(AsyncIslandPlayerTicks.islandOnlyIngressLocked(
                        state, listener, f.player, state.session.view()));
                assertFalse(AsyncIslandPlayerTicks.islandOnlyIngressLocked(
                        state, listener, otherPlayer, state.session.view()), "player identity must match");
                assertFalse(AsyncIslandPlayerTicks.mayTakeIngressTaskLocked(state, otherListener));

                state.mainIngress.addLast(new InboundPacket(new ServerboundKeepAlivePacket(2L), otherListener));
                assertFalse(AsyncIslandPlayerTicks.islandOnlyIngressLocked(
                        state, listener, f.player, state.session.view()), "a foreign listener at the tail blocks");
                state.mainIngress.removeLast();

                state.mainIngress.addLast(new InboundPacket(command, listener));
                assertFalse(AsyncIslandPlayerTicks.islandOnlyIngressLocked(
                        state, listener, f.player, state.session.view()), "an island-safe head cannot overtake a command");
                state.mainIngress.removeLast();

                var interaction = new InboundPacket(attack, listener);
                state.mainIngress.addLast(interaction);
                assertTrue(AsyncIslandPlayerTicks.islandOnlyIngressLocked(
                        state, listener, f.player, state.session.view()));
                state.mainInteractionPacket = interaction;
                assertFalse(AsyncIslandPlayerTicks.islandOnlyIngressLocked(
                        state, listener, f.player, state.session.view()), "the exact Main interaction stays on Main");
            }
        }
    }

    /**
     * With the movement check off (a game rule), a client may step any distance, and the next packet of the
     * tick acts at the new place. Main takes the step, the rest of the tick's packets and the player's body.
     */
    @Test
    void aStepOutOfTheIslandLeavesTheTickToMain() throws Exception {
        try (Fixture f = new Fixture()) {
            set(ServerCommonPacketListenerImpl.class, f.player.connection, "connection", f.bindWire(new EmbeddedChannel()));
            f.withIngressMain(() -> f.onWorker(worker -> f.withCoordinatorClaim(worker, () -> {
                var state = f.player.state;
                var listener = (TestListener) f.player.connection;
                state.listenerGate = listener;
                f.position(8, 0, f.neighbor.gridKey);
                var inside = new ServerboundMovePlayerPacket.Pos(5.0, 64.0, 5.0, true, false);
                var outside = new InboundPacket(
                        new ServerboundMovePlayerPacket.PosRot(1000.5, 64.0, 8.5, 0.0F, 0.0F, true, false), listener);
                var after = new InboundPacket(new ServerboundKeepAlivePacket(2L), listener);
                List<String> effects = new ArrayList<>();
                listener.keepAliveBody = () -> {
                    effects.add("keep alive");
                    assertFalse(AsyncIslandPacketPolicy.requiresMainInteraction(inside, f.player, f.island));
                    assertFalse(AsyncIslandPacketPolicy.requiresMainInteraction(
                            new ServerboundMovePlayerPacket.StatusOnly(true, false), f.player, f.island));
                    listener.awaitsTeleport = true;
                    assertFalse(AsyncIslandPacketPolicy.requiresMainInteraction(outside.packet(), f.player, f.island),
                            "after a teleport vanilla ignores the old position");
                    assertFalse(AsyncIslandPacketPolicy.requiresMainInteraction(
                            new ServerboundAcceptTeleportationPacket(7, 5.0, 64.0, 5.0, 0.0F, 0.0F), f.player, f.island));
                    assertTrue(AsyncIslandPacketPolicy.requiresMainInteraction(
                            new ServerboundAcceptTeleportationPacket(7, 1000.5, 64.0, 8.5, 0.0F, 0.0F), f.player, f.island),
                            "the answer to a teleport carries a step of its own");
                    listener.awaitsTeleport = false;
                };
                for (var inbound : List.of(new InboundPacket(new ServerboundKeepAlivePacket(1L), listener), outside, after)) {
                    assertTrue(state.session.enqueuePacket(f.owner, inbound).isPresent());
                }

                var permit = state.session.tryReserveEarly(f.owner, f.island.domain.tickToken()).orElseThrow();
                assertEquals("PACKET_HANDOFF", f.replayPackets(permit));
                assertEquals(List.of("keep alive"), effects, "nothing behind the step runs on the island");
                assertSame(outside, state.mainInteractionPacket);
                assertTrue(state.fallbackEntityAfterHandoff, "Main owes the player's body at the new place");
                var handoff = state.session.preparePacketPrefixMainHandoff(permit).orElseThrow();
                assertTrue(state.session.acceptMainHandoff(handoff));
                assertEquals(List.of(outside, after), state.session.completeMainHandoff(handoff).orElseThrow()
                        .stream().map(IslandPlayerTurnSession.PacketEnvelope::packet).toList());
            })));
        }
    }

    @Test
    void startedDecisionRetainsMainOwnershipUntilTheTaggedCommandRuns() throws Exception {
        try (Fixture f = new Fixture()) {
            f.withIngressMain(() -> {
                var state = f.player.state;
                var listener = f.player.connection;
                assertTrue(f.finishSessionOnMain(f.owner).isEmpty());
                List<String> effects = new ArrayList<>();
                f.enqueueIngress(InboundPacket.listenerTick(listener, () -> effects.add("listener")));

                // Substitute the mixin capture only; publish the real tagged Main command.
                var capture = AsyncIslandPacketContinuations.ContinuationOwner.class.getDeclaredConstructor(
                        ServerGamePacketListenerImpl.class, ServerPlayer.class,
                        AsyncIslandPlayerTicks.PlayerState.class, ServerLevel.class, RegionizedServer.class, long.class);
                capture.setAccessible(true);
                var owner = capture.newInstance(listener, f.player, state, f.level, f.runtime,
                        f.player.fabrolia$playerLifecycleEpoch());
                Runnable command = AsyncIslandPacketContinuations.enqueueMainCommand(
                        owner, "test command", () -> effects.add("command"));
                assertNotNull(command);
                synchronized (state) {
                    assertTrue(AsyncIslandPlayerTicks.mayTakeIngressTaskLocked(state, listener),
                            "the decision is still queued; checking its ticket does not inspect the FIFO");
                }

                f.mainTasks.remove().run();
                assertEquals(List.of("listener"), effects, "the decision must stop before the tagged slot");
                synchronized (state) {
                    assertFalse(AsyncIslandPlayerTicks.mayTakeIngressTaskLocked(state, listener),
                            "an already-claimed drain cannot be taken even between handlers");
                }
                command.run();
                assertEquals(List.of("listener", "command"), effects);
                synchronized (state) {
                    assertTrue(AsyncIslandPlayerTicks.mayTakeIngressTaskLocked(state, listener),
                            "the exact command released the Main ownership cut");
                }
            });
        }
    }

    /** /tick freeze right after a merge: the island that owns the player is retired and in no list of live ones. */
    @Test
    void frozenServerTakesAPlayerWhoseIslandAMergeRetired() throws Exception {
        try (Fixture f = new Fixture()) {
            f.withIngressMain(() -> {
                exposeAtStop(f.level.getServer(), List.of(f.player), List.of());
                var state = f.player.state;
                state.listenerGate = f.player.connection;
                state.listedIsland = f.island;
                f.island.playerStates.add(state);
                f.runtime.islandRegistry.applyRebuildCells(List.of(), 0L);
                f.island.retired = true;
                assertFalse(f.runtime.islandRegistry.islands().contains(f.island));

                assertTrue(AsyncIslandPlayerTicks.anyIslandOwnsPlayer(f.level.getServer()));
                AsyncIslandPlayerTicks.clearIslands(f.runtime);
                assertEquals(IslandPlayerTurnSession.Phase.MAIN_HANDOFF, state.session.view().phase());

                AsyncIslandPlayerTicks.landFrozenHandoffs(f.level.getServer());
                assertEquals(IslandPlayerTurnSession.Phase.MAIN, state.session.view().phase(),
                        "Main has the player before the bodies of the frozen tick");
                assertFalse(AsyncIslandPlayerTicks.anyIslandOwnsPlayer(f.level.getServer()));
                f.drainPlayerWork();
            });
        }
    }

    /** Game time stands still while frozen: every such tick is one of its own, not the last running one again. */
    @Test
    void everyFrozenTickHasItsOwnEntityBody() throws Exception {
        try (Fixture f = new Fixture()) {
            f.withIngressMain(() -> withTestClock(() -> {
                f.finishSessionOnMain(f.owner);
                MainClock.publishForTest(42L, 0L, 50_000_000L);
                var state = f.player.state;
                for (int tick = 0; tick < 3; tick++) {
                    state.handoffSourceL = state.handoffSourceMainL = state.lastEntityOrdinalL = 42L;
                    state.owedHandoffEntityL = 42L;
                    assertTrue(AsyncIslandPlayerTicks.deferGlobalPassPlayerTick(f.player),
                            "in a running tick 42 this body has been served");
                    assertFalse(AsyncIslandPlayerTicks.deferFrozenPassPlayerTick(f.player));
                }

                f.enqueueIngress(InboundPacket.listenerTick(f.player.connection, () -> {}));
                state.owedHandoffEntityL = 42L;
                assertTrue(AsyncIslandPlayerTicks.deferFrozenPassPlayerTick(f.player));
                assertEquals(List.of(false, true),
                        state.mainIngress.stream().map(InboundPacket::entityOrdinal).toList(),
                        "the body follows the listener tick that is still queued");
                state.mainIngress.clear();
                state.owedMainEntityOrdinals = 0;
            }));
        }
    }

    @Test
    void frozenPassRunsWhatKeepsTickingUnderItsIslandsClaim() throws Exception {
        try (Fixture f = new Fixture()) {
            f.withIngressMain(() -> {
                f.finishSessionOnMain(f.owner);
                var rate = new net.minecraft.world.TickRateManager();
                rate.setFrozen(true);
                rate.tick();
                f.level.rate = rate;
                var item = (net.minecraft.world.entity.item.ItemEntity) unsafe()
                        .allocateInstance(net.minecraft.world.entity.item.ItemEntity.class);
                set(Entity.class, item, "passengers", com.google.common.collect.ImmutableList.of());
                var ticked = new ArrayList<Entity>();
                java.util.function.Consumer<Entity> vanilla = entity -> {
                    assertTrue(IslandCommands.mainHolds(f.island), "a unit that began before the freeze may still run");
                    ticked.add(entity);
                };
                for (Entity entity : List.of(item, f.player)) {
                    f.runtime.tickWhileFrozen(entity, vanilla);
                }
                assertEquals(List.of(f.player), ticked);
                assertFalse(IslandCommands.mainHolds(f.island));
            });
        }
    }

    @Test
    void handoffEntityDebtCoversOnlyItsOwnMainTickAcrossRepeatedHandoffs() throws Exception {
        try (Fixture f = new Fixture()) {
            f.withIngressMain(() -> withTestClock(() -> {
                var effects = new ArrayList<String>();
                f.captureMainEntityBodies(effects);
                var state = f.player.state;
                state.nextSessionEpoch.set(2L);
                for (long t : new long[]{42L, 63L}) {
                    MainClock.publishForTest(t, 0L, 50_000_000L);
                    state.lastIslandTurnL = t - 1;
                    AsyncIslandPlayerTicks.invalidateForLifecycleMutation(
                            f.player, RegionalPlayerEntityTicksV2.LifecycleMutationKind.SOFT_HANDOFF);
                    f.player.fabrolia$bumpPlayerLifecycleEpoch();

                    int before = effects.size();
                    assertTrue(AsyncIslandPlayerTicks.deferGlobalPassPlayerTick(f.player));
                    assertTrue(AsyncIslandPlayerTicks.deferGlobalPassPlayerTick(f.player),
                            "a second visit to the same Main ordinal must not consume the receipt");
                    f.drainPlayerWork();
                    assertEquals(before + 1, effects.size(), "the handoff owns exactly one E");
                    assertTrue(AsyncIslandPlayerTicks.deferGlobalPassPlayerTick(f.player),
                            "closing the handoff does not reopen that Main ordinal");

                    MainClock.publishForTest(t + 5, 0L, 50_000_000L);
                    f.onWorker(worker -> f.withCoordinatorClaim(worker, () -> {
                        f.island.domain.unitGameTime = t;
                        synchronized (state) {
                            var owner = invokePlayerTicks("ensureOwner",
                                    new Class<?>[]{AsyncIslandPlayerTicks.PlayerState.class,
                                            ServerPlayer.class, ServerGamePacketListenerImpl.class,
                                            RegionizedServer.class, IslandRegistry.PIsland.class,
                                            EpochDomain.class, IslandPlayerTurnSession.PlayerKind.class},
                                    state, f.player, f.player.connection, f.runtime, f.island,
                                    f.island.domain, IslandPlayerTurnSession.PlayerKind.REAL);
                            assertNotNull(owner,
                                    "a lagging island reaching the old number is not in the old Main tick");
                            assertSame(owner, state.session.view().owner());
                        }
                    }));
                }
                assertEquals(List.of("E", "E"), effects);
            }));
        }
    }

    private enum AdvanceAt {
        HEAD_GAP, HEAD_GAP_THEN_EVICTION, EARLY, LATE;

        boolean atHead() {
            return this == HEAD_GAP || this == HEAD_GAP_THEN_EVICTION;
        }
    }

    @ParameterizedTest
    @CsvSource({"false,false,LATE", "true,false,LATE", "true,true,LATE", "true,false,EARLY", "true,true,EARLY",
            "true,false,HEAD_GAP", "false,false,HEAD_GAP",
            "true,false,HEAD_GAP_THEN_EVICTION", "false,false,HEAD_GAP_THEN_EVICTION"})
    void routedKickWaitsForTheExactEarlyDoneTurn(boolean loopSawOpen, boolean ridden, AdvanceAt advance) throws Exception {
        try (Fixture f = new Fixture()) {
            var channel = new EmbeddedChannel();
            try {
                f.withIngressMain(() -> withTestClock(() -> {
                    long t = 100L;
                    MainClock.publishForTest(t, 0L, 50_000_000L);
                    Connection wire = f.bindWire(channel);
                    TestListener listener = (TestListener) f.player.connection;
                    var effects = new ArrayList<String>();
                    listener.tickBody = () -> effects.add("L");
                    listener.disconnectBody = () -> effects.add("disconnect");
                    if (loopSawOpen) assertTrue(AsyncIslandPlayerTicks.connectedForConnectionTick(wire, true, true));

                    var entered = new java.util.concurrent.CountDownLatch(1);
                    var observed = new java.util.concurrent.CountDownLatch(1);
                    var packets = new AtomicInteger();
                    if (advance.atHead()) {
                        AsyncIslandPlayerTicks.classifyAsRealPlayerForTest(TestPlayer.class);
                        f.level.rate = new net.minecraft.server.ServerTickRateManager(f.level.getServer());
                        f.island.logicalTick = t - 1L;
                        f.island.domain.unitGameTime = t;
                        f.island.playerStates.add(f.player.state);
                        assertTrue(f.player.state.session.enqueuePacket(f.owner, new InboundPacket(
                                new NestedMainCommandTaskTest.InProcess(packets::incrementAndGet), listener)).isPresent());
                    }
                    var worker = f.submitWorker(owner -> f.withCoordinatorClaim(owner, () -> {
                        if (advance.atHead()) {
                            AsyncIslandPlayerTicks.replayHeadPackets(f.runtime, f.island);
                            assertEquals(1, packets.get());
                            assertEquals(IslandPlayerTurnSession.Phase.ISLAND_READY, f.player.state.session.phase());
                            entered.countDown();
                            assertTrue(observed.await(5, TimeUnit.SECONDS));
                        }
                        var early = f.publishEarly(t, () -> {
                            if (advance == AdvanceAt.EARLY) {
                                entered.countDown();
                                assertTrue(observed.await(5, TimeUnit.SECONDS));
                            }
                        });
                        effects.add("E");
                        // This player also crossed out of its source during the early/late
                        // interval, so an owed listener slot must travel through Main ingress.
                        f.moveOffSource();
                        java.util.function.BooleanSupplier kick = () -> {
                            if (ridden) {
                                assertTrue(IslandCommands.mainHolds(f.island));
                                assertNotNull(f.island.riddenLend);
                                assertFalse(IslandCommands.mainFenceOwns(f.island));
                            } else {
                                assertTrue(IslandCommands.mainFenceOwns(f.island));
                            }
                            if (loopSawOpen && advance == AdvanceAt.LATE) {
                                MainClock.publishForTest(t + 1, 0L, 50_000_000L);
                                assertTrue(AsyncIslandPlayerTicks.connectedForConnectionTick(wire, true, true),
                                        "a newer open check must not replace the outstanding slot's receipt");
                            }
                            if (advance == AdvanceAt.HEAD_GAP_THEN_EVICTION) {
                                for (long l = t + 2L; l <= t + Long.SIZE + 2L; l++) {
                                    MainClock.publishForTest(l, 0L, 50_000_000L);
                                    assertTrue(AsyncIslandPlayerTicks.connectedForConnectionTick(wire, true, true));
                                }
                            }
                            wire.disconnect(new DisconnectionDetails(Component.literal("kicked")));
                            wire.handleDisconnection();
                            assertTrue(f.player.state.session.isAwaitingRealLate(early));
                            assertTrue(f.player.state.mainDisconnectPending);
                            assertEquals(List.of("E"), effects, "teardown cannot cross the owed slot");
                            return true;
                        };
                        assertTrue(ridden ? IslandCommands.routeEntityOrdinal(f.runtime, f.island, kick)
                                : IslandCommands.routeFencedIslandBody(f.runtime, f.island, "kick test", kick));
                        AsyncIslandPlayerTicks.runLate(f.island);
                        assertEquals(early.turnToken(), f.player.state.session.view().ledger().lastTerminalToken());
                    }));
                    if (advance != AdvanceAt.LATE) {
                        try {
                            assertTrue(entered.await(5, TimeUnit.SECONDS));
                            MainClock.publishForTest(t + 1, 0L, 50_000_000L);
                            assertTrue(AsyncIslandPlayerTicks.connectedForConnectionTick(wire, true, true));
                        } finally {
                            observed.countDown();
                        }
                    }
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (!IslandCommands.hasRoutedPending() && !worker.isDone()
                            && System.nanoTime() < deadline) {
                        Thread.onSpinWait();
                    }
                    if (worker.isDone()) worker.get(5, TimeUnit.SECONDS);
                    assertTrue(IslandCommands.hasRoutedPending());
                    IslandCommands.drainRoutedBatch();
                    worker.get(5, TimeUnit.SECONDS);

                    f.drainPlayerWork();
                    List<String> expected = loopSawOpen
                            ? List.of("E", "L", "disconnect") : List.of("E", "disconnect");
                    assertEquals(expected, effects);
                    assertEquals(IslandPlayerTurnSession.Phase.DISCONNECTED, f.player.state.session.view().phase());
                    wire.handleDisconnection();
                    listener.onDisconnect(new DisconnectionDetails(Component.literal("duplicate")));
                    f.drainPlayerWork();
                    assertEquals(expected, effects, "neither callback delivery path can repeat teardown");
                }));
            } finally {
                AsyncIslandPlayerTicks.classifyAsRealPlayerForTest(null);
                channel.finishAndReleaseAll();
            }
        }
    }

    /**
     * The player mounts between the halves of its turn, whose listener tick then goes to Main. The vehicle ticks it
     * once more in the same tick, as in vanilla, and brings no second listener tick.
     */
    @Test
    void aVehiclesBodyBringsNoListenerTickTheTurnStillOwes() throws Exception {
        try (Fixture f = new Fixture()) {
            var channel = new EmbeddedChannel();
            try {
                f.withIngressMain(() -> withTestClock(() -> {
                    long t = 100L;
                    MainClock.publishForTest(t, 0L, 50_000_000L);
                    f.bindWire(channel);
                    TestListener listener = (TestListener) f.player.connection;
                    var effects = new ArrayList<String>();
                    listener.tickBody = () -> effects.add("L");
                    AsyncIslandPlayerTicks.runMainListenerTick(listener, () -> effects.add("Main L"));
                    f.onWorker(worker -> f.withCoordinatorClaim(worker, () -> {
                        f.publishEarly(t);
                        f.moveOffSource();
                        AsyncIslandPlayerTicks.runLate(f.island);
                    }));
                    java.util.function.BooleanSupplier vehicle = () -> {
                        AsyncIslandPlayerTicks.noteMainEntityBody(f.player);
                        return true;
                    };
                    IslandClock.callWithRoutedOwnerTime(t, vehicle);
                    f.drainPlayerWork();
                    IslandClock.callWithRoutedOwnerTime(t, vehicle);
                    IslandClock.callWithRoutedOwnerTime(t + 1, vehicle);
                    f.drainPlayerWork();
                    assertEquals(List.of("L"), effects);
                }));
            } finally {
                channel.finishAndReleaseAll();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void transferredSlotPrecedesDistinctDestinationOrdinalsAndNeverReplays(boolean advanceMain) throws Exception {
        try (Fixture f = new Fixture()) {
            var channel = new EmbeddedChannel();
            try {
                f.withIngressMain(() -> withTestClock(() -> {
                    long source = 100L;
                    MainClock.publishForTest(source, 0L, 50_000_000L);
                    f.bindWire(channel);
                    TestListener listener = (TestListener) f.player.connection;
                    var effects = new ArrayList<String>();
                    f.captureMainEntityBodies(effects);
                    listener.tickBody = () -> effects.add("source L");
                    f.onWorker(worker -> f.withCoordinatorClaim(worker, () -> {
                        f.publishEarly(source);
                        effects.add("source E");
                        f.moveOffSource();
                    }));
                    assertTrue(AsyncIslandPlayerTicks.deferGlobalPassPlayerTick(f.player));
                    assertTrue(AsyncIslandPlayerTicks.deferGlobalPassPlayerTick(f.player));

                    if (advanceMain) {
                        // Main advances while the source unit still owes L=100. Exercise both
                        // event orders: loop before the E marker, then E before loop.
                        MainClock.publishForTest(source + 1, 0L, 50_000_000L);
                        AsyncIslandPlayerTicks.runMainListenerTick(listener, () -> effects.add("L101"));
                        assertTrue(AsyncIslandPlayerTicks.deferGlobalPassPlayerTick(f.player));
                        MainClock.publishForTest(source + 2, 0L, 50_000_000L);
                        assertTrue(AsyncIslandPlayerTicks.deferGlobalPassPlayerTick(f.player));
                        AsyncIslandPlayerTicks.runMainListenerTick(listener, () -> effects.add("L102"));
                    }

                    f.onWorker(worker -> f.withCoordinatorClaim(worker,
                            () -> AsyncIslandPlayerTicks.runLate(f.island)));
                    if (advanceMain) {
                        // Run the real closer, then stop before Main ingress. The next
                        // global pass visits a now-MAIN player. Pre-4: the late close
                        // entered MAIN_HANDOFF itself, so its closer is the one Main task.
                        assertEquals(IslandPlayerTurnSession.Phase.MAIN_HANDOFF,
                                f.player.state.session.view().phase());
                        f.mainTasks.remove().run();
                        assertEquals(IslandPlayerTurnSession.Phase.MAIN, f.player.state.session.view().phase());
                        assertEquals(List.of("source E"), effects);
                        MainClock.publishForTest(source + 3, 0L, 50_000_000L);
                        assertTrue(AsyncIslandPlayerTicks.deferGlobalPassPlayerTick(f.player),
                                "the next global E must queue behind the detached ingress");
                        AsyncIslandPlayerTicks.runMainListenerTick(listener, () -> effects.add("L103"));
                    }
                    f.drainPlayerWork();
                    List<String> landed = advanceMain
                            ? List.of("source E", "source L", "E", "L101", "E", "L102", "E", "L103")
                            : List.of("source E", "source L");
                    assertEquals(landed, effects);
                    if (!advanceMain) {
                        assertTrue(AsyncIslandPlayerTicks.deferGlobalPassPlayerTick(f.player),
                                "the old source E stays served after the Main handoff closes");
                        AsyncIslandPlayerTicks.runMainListenerTick(listener,
                                () -> fail("a second listener of the transferred tick must not run"));
                    }

                    MainClock.publishForTest(MainClock.tick() + 1, 0L, 50_000_000L);
                    assertFalse(AsyncIslandPlayerTicks.deferGlobalPassPlayerTick(f.player));
                    f.level.tickNonPassenger(f.player);
                    AsyncIslandPlayerTicks.runMainListenerTick(listener, () -> effects.add("native L"));
                    f.drainPlayerWork();
                    var expected = new ArrayList<>(landed);
                    expected.addAll(List.of("E", "native L"));
                    assertEquals(expected, effects, "no retained work leaks into the next native Main turn");
                }));
            } finally {
                channel.finishAndReleaseAll();
            }
        }
    }

    /**
     * Pre-4 (P2 crash, run f264-p4h5-cutdc-2) end to end: a far same-level move on fenced Main
     * between the halves (moveOffSource: the real soft lifecycle mutation, then the player in a
     * chunk with no island owner), the island's real late close of the transferred slot with its
     * listener marker, then, before Main polls any task, the topology rebuild's reroute of the
     * player's self-tracker under the all-island quiesce. The old close left ISLAND_READY with the
     * mutation pending, and the guard threw "A5 topology-gap handoff lost its exact player/session
     * binding: auditedLifecycleMutationPending lifecycleInvalidated". Now the close is already in
     * MAIN_HANDOFF: the tracker joins that handoff, Main's queue closes it and runs the owed
     * listener tick once.
     */
    @Test
    void aTopologyRebuildBeforeMainPollsHandsTheTrackerToTheTransferredLateClose() throws Exception {
        try (Fixture f = new Fixture()) {
            var channel = new EmbeddedChannel();
            try {
                f.withIngressMain(() -> withTestClock(() -> {
                    long source = 100L;
                    MainClock.publishForTest(source, 0L, 50_000_000L);
                    f.bindWire(channel);
                    TestListener listener = (TestListener) f.player.connection;
                    var effects = new ArrayList<String>();
                    listener.tickBody = () -> effects.add("source L");
                    TestPlayerTracker tracker = new TestPlayerTracker(f.player, f.island);
                    tracker.onSend = () -> effects.add("publication");
                    IslandEntityTracking.registerPlayerTracker(tracker);
                    synchronized (f.player.state) {
                        f.player.state.trackingPublication.admit(tracker, null, f.owner, f.island);
                    }
                    try {
                        f.onWorker(worker -> f.withCoordinatorClaim(worker, () -> {
                            f.publishEarly(source);
                            effects.add("source E");
                            f.moveOffSource();
                        }));
                        f.onWorker(worker -> f.withCoordinatorClaim(worker,
                                () -> AsyncIslandPlayerTicks.runLate(f.island)));
                        assertNull(f.runtime.islandOwnerOfChunk(f.player.chunkPosition().pack()),
                                "the player stands in a chunk without an island owner");
                        assertFalse(f.mainTasks.isEmpty(), "Main has not polled the close's task");
                        assertEquals(List.of("source E"), effects);

                        // IslandEntityTracking.reroute's ownerless-chunk branch: detach, then hand
                        // the tracker to the session. reroute classifies the player first, and this
                        // fixture's player subclass is not the exact ServerPlayer class.
                        boolean took = f.runtime.quiesceAllIslands();
                        Throwable release = null;
                        try {
                            synchronized (tracker) {
                                tracker.fabrolia$setIslandTrackingOwner(null);
                                assertTrue(AsyncIslandPlayerTicks.handoffTrackingTopologyGapLocked(
                                        f.player, tracker, IslandPlayerTurnSession.PlayerKind.REAL));
                            }
                        } finally {
                            if (took) release = f.runtime.releaseAllIslands(null);
                        }
                        assertNull(release);
                        synchronized (tracker) {
                            assertTrue(AsyncIslandPlayerTicks.ownsTrackingTopologyGap(f.player, tracker),
                                    "the tracker joined the in-flight handoff");
                        }
                        assertEquals(IslandPlayerTurnSession.Phase.MAIN_HANDOFF,
                                f.player.state.session.view().phase());

                        f.drainPlayerWork();
                        assertEquals(IslandPlayerTurnSession.Phase.MAIN,
                                f.player.state.session.view().phase());
                        assertEquals(1, effects.stream().filter("source L"::equals).count(),
                                "the owed listener tick ran exactly once, on Main");
                        assertEquals("source E", effects.get(0));
                        assertNull(f.player.state.pendingRealLate);
                        assertEquals(List.of("source E", "source L", "publication"), effects,
                                "the owed listener tick, then the tracker's publication");
                        assertNull(f.player.state.trackingTopologyGap, "the gap receipt settled");
                    } finally {
                        IslandEntityTracking.unregisterPlayerTracker(tracker);
                    }
                }));
            } finally {
                channel.finishAndReleaseAll();
            }
        }
    }

    /**
     * Pre-4: the death-late close is the other post-physics close that owes a Main handoff. A
     * death between the halves keeps the listener tick on the source island (vanilla runs it
     * for the dying player), and the close then enters MAIN_HANDOFF in its own cut, with no
     * receipt in Main's queue, as the transferred slot does.
     */
    @Test
    void aDeathBetweenTheHalvesClosesTheLateHalfIntoItsMainHandoff() throws Exception {
        try (Fixture f = new Fixture()) {
            var channel = new EmbeddedChannel();
            try {
                f.withIngressMain(() -> withTestClock(() -> {
                    long source = 100L;
                    MainClock.publishForTest(source, 0L, 50_000_000L);
                    f.bindWire(channel);
                    TestListener listener = (TestListener) f.player.connection;
                    var effects = new ArrayList<String>();
                    listener.tickBody = () -> effects.add("source L");
                    long closes = AsyncIslandPlayerTicks.LATE_CLOSE_HANDOFFS.sum();
                    f.onWorker(worker -> f.withCoordinatorClaim(worker, () -> {
                        f.publishEarly(source);
                        effects.add("source E");
                        // ServerPlayer.die between the halves: the death lifecycle edge, then
                        // the epoch bump of its lease; the player stays in its level.
                        f.player.dead = true;
                        AsyncIslandPlayerTicks.invalidateForLifecycleMutation(
                                f.player, RegionalPlayerEntityTicksV2.LifecycleMutationKind.DEATH);
                        f.player.fabrolia$bumpPlayerLifecycleEpoch();
                    }));
                    f.onWorker(worker -> f.withCoordinatorClaim(worker,
                            () -> AsyncIslandPlayerTicks.runLate(f.island)));
                    assertEquals(List.of("source E", "source L"), effects,
                            "the dying player's listener tick ran on its source island");
                    assertEquals(closes + 1, AsyncIslandPlayerTicks.LATE_CLOSE_HANDOFFS.sum());
                    assertEquals(IslandPlayerTurnSession.Phase.MAIN_HANDOFF,
                            f.player.state.session.view().phase(),
                            "the close entered its handoff before Main polled anything");
                    assertNotNull(f.player.state.publishedCloser);
                    f.drainPlayerWork();
                    assertEquals(IslandPlayerTurnSession.Phase.MAIN,
                            f.player.state.session.view().phase());
                    assertNull(f.player.state.publishedCloser,
                            "a finished handoff names its source island, which would keep a removed level in memory");
                    assertEquals(List.of("source E", "source L"), effects);
                }));
            } finally {
                channel.finishAndReleaseAll();
            }
        }
    }

    /**
     * Pre-5 (runs f264-p4kick-dimnone-1, f264-p5cart-diag-1): a command-block minecart ticked
     * after the player runs {@code execute in minecraft:the_nether run tp <player> ...}; Main runs
     * the routed command between the player's halves. The Nether teleport retires the bound
     * self tracker and registers a successor that no island cadence owns. The tracking snapshot
     * before the late slot failed stop on it with "real-player late publication lost its
     * admitted cadence", although that slot hands the turn to Main and publishes nothing on the
     * island. Now the snapshot releases the tracker to that transfer, and Main runs the owed
     * listener tick once.
     */
    @Test
    void aCrossDimensionTeleportBetweenTheHalvesReleasesTheTrackerToTheMainLateTransfer()
            throws Exception {
        try (Fixture f = new Fixture()) {
            var channel = new EmbeddedChannel();
            try {
                f.withIngressMain(() -> withTestClock(() -> {
                    long source = 100L;
                    MainClock.publishForTest(source, 0L, 50_000_000L);
                    f.bindWire(channel);
                    TestListener listener = (TestListener) f.player.connection;
                    var effects = new ArrayList<String>();
                    listener.tickBody = () -> effects.add("source L");
                    TestPlayerTracker overworld = f.admittedTracker(effects);
                    TestPlayerTracker nether = new TestPlayerTracker(f.player, null);
                    nether.onSend = () -> effects.add("successor publication");
                    long releases = AsyncIslandPlayerTicks.LATE_TRACKING_RELEASES.sum();
                    long transfers = AsyncIslandPlayerTicks.MAIN_LATE_TRANSFERS.sum();
                    long closes = AsyncIslandPlayerTicks.LATE_CLOSE_HANDOFFS.sum();
                    try {
                        f.onWorker(worker -> f.withCoordinatorClaim(worker, () -> {
                            f.publishEarly(source);
                            effects.add("source E");
                            f.teleportToAnotherLevel(overworld, nether);
                        }));
                        // IslandTickUnit's barrier publication: the general flush, then runLate.
                        f.onWorker(worker -> f.withCoordinatorClaim(worker,
                                () -> IslandEntityTracking.flush(f.runtime, f.island)));
                        assertEquals(releases + 1, AsyncIslandPlayerTicks.LATE_TRACKING_RELEASES.sum(),
                                "the snapshot released the replaced tracker to the late slot's transfer");
                        AsyncIslandPlayerTicks.PendingLate pending = f.player.state.pendingRealLate;
                        assertNotNull(pending);
                        assertTrue(pending.trackingReleasedToMainLate);
                        f.onWorker(worker -> f.withCoordinatorClaim(worker,
                                () -> AsyncIslandPlayerTicks.runLate(f.island)));
                        assertEquals(transfers + 1, AsyncIslandPlayerTicks.MAIN_LATE_TRANSFERS.sum(),
                                "the late slot handed the owed listener tick to Main");
                        assertEquals(closes + 1, AsyncIslandPlayerTicks.LATE_CLOSE_HANDOFFS.sum());
                        assertEquals(IslandPlayerTurnSession.Phase.MAIN_HANDOFF,
                                f.player.state.session.view().phase());
                        assertEquals(List.of("source E"), effects,
                                "no listener tick and no publication ran on the source island");

                        f.drainPlayerWork();
                        assertEquals(IslandPlayerTurnSession.Phase.MAIN,
                                f.player.state.session.view().phase());
                        assertEquals(1, effects.stream().filter("source L"::equals).count(),
                                "the owed listener tick ran exactly once, on Main");
                        assertEquals("source E", effects.get(0));
                        assertNull(f.player.state.pendingRealLate);
                        assertEquals(0, overworld.publications, "the retired generation never published");
                    } finally {
                        IslandEntityTracking.unregisterPlayerTracker(nether);
                        IslandEntityTracking.unregisterPlayerTracker(overworld);
                    }
                }));
            } finally {
                channel.finishAndReleaseAll();
            }
        }
    }

    /**
     * Pre-5 guard: a same-level move off the island between the halves is also a Main
     * transfer, but its tracker keeps the admitted cadence. The snapshot keeps it out of the
     * general flush exactly as before, and nothing is released.
     */
    @Test
    void aSameLevelMoveOffTheIslandKeepsItsAdmittedTrackerOutOfTheGeneralFlush() throws Exception {
        try (Fixture f = new Fixture()) {
            var channel = new EmbeddedChannel();
            try {
                f.withIngressMain(() -> withTestClock(() -> {
                    long source = 100L;
                    MainClock.publishForTest(source, 0L, 50_000_000L);
                    f.bindWire(channel);
                    TestListener listener = (TestListener) f.player.connection;
                    var effects = new ArrayList<String>();
                    listener.tickBody = () -> effects.add("source L");
                    TestPlayerTracker tracker = f.admittedTracker(effects);
                    long releases = AsyncIslandPlayerTicks.LATE_TRACKING_RELEASES.sum();
                    long transfers = AsyncIslandPlayerTicks.MAIN_LATE_TRANSFERS.sum();
                    try {
                        f.onWorker(worker -> f.withCoordinatorClaim(worker, () -> {
                            f.publishEarly(source);
                            effects.add("source E");
                            f.moveOffSource();
                        }));
                        f.onWorker(worker -> f.withCoordinatorClaim(worker,
                                () -> IslandEntityTracking.flush(f.runtime, f.island)));
                        assertEquals(List.of("source E"), effects,
                                "the general flush did not publish the queued player's tracker");
                        assertSame(f.island, tracker.fabrolia$islandTrackingOwner());
                        assertTrue(f.island.pendingEntityUpdates.contains(tracker));
                        assertEquals(releases, AsyncIslandPlayerTicks.LATE_TRACKING_RELEASES.sum());
                        assertFalse(f.player.state.pendingRealLate.trackingReleasedToMainLate);
                        f.onWorker(worker -> f.withCoordinatorClaim(worker,
                                () -> AsyncIslandPlayerTicks.runLate(f.island)));
                        assertEquals(transfers + 1, AsyncIslandPlayerTicks.MAIN_LATE_TRANSFERS.sum());
                        assertEquals(IslandPlayerTurnSession.Phase.MAIN_HANDOFF,
                                f.player.state.session.view().phase());
                        f.drainPlayerWork();
                        assertEquals(IslandPlayerTurnSession.Phase.MAIN,
                                f.player.state.session.view().phase());
                        assertEquals(1, effects.stream().filter("source L"::equals).count());
                    } finally {
                        IslandEntityTracking.unregisterPlayerTracker(tracker);
                    }
                }));
            } finally {
                channel.finishAndReleaseAll();
            }
        }
    }

    /**
     * Pre-5 guard: the same replaced tracker without any recorded lifecycle cut is not a
     * transfer. The late slot would run here and publish, so the snapshot still fails stop
     * and names the legs that broke.
     */
    @Test
    void aReplacedTrackerWithoutALifecycleCutStillFailsStop() throws Exception {
        Fixture f = new Fixture();
        Throwable[] selected = new Throwable[1];
        try {
            var channel = new EmbeddedChannel();
            try {
                f.withIngressMain(() -> withTestClock(() -> {
                    long source = 100L;
                    MainClock.publishForTest(source, 0L, 50_000_000L);
                    f.bindWire(channel);
                    var effects = new ArrayList<String>();
                    ((TestListener) f.player.connection).tickBody = () -> effects.add("source L");
                    TestPlayerTracker overworld = f.admittedTracker(effects);
                    TestPlayerTracker nether = new TestPlayerTracker(f.player, null);
                    long releases = AsyncIslandPlayerTicks.LATE_TRACKING_RELEASES.sum();
                    try {
                        f.onWorker(worker -> f.withCoordinatorClaim(worker, () -> {
                            f.publishEarly(source);
                            f.replaceTrackerInAnotherLevel(overworld, nether);
                        }));
                        var failure = assertThrows(java.util.concurrent.ExecutionException.class,
                                () -> f.onWorker(worker -> f.withCoordinatorClaim(worker,
                                        () -> IslandEntityTracking.flush(f.runtime, f.island))));
                        selected[0] = failure.getCause();
                        assertInstanceOf(IllegalStateException.class, failure.getCause());
                        String message = failure.getCause().getMessage();
                        assertTrue(message.startsWith(
                                "real-player late publication lost its admitted cadence: "
                                        + "player=test player phase=EARLY_DONE liveTracker=true"), message);
                        assertTrue(message.contains(" binding=false boundTracker=none cadence=none "
                                + "trackerOwner=none member=false invalidated=false audited=false "
                                + "hard=false"), message);
                        assertEquals(releases, AsyncIslandPlayerTicks.LATE_TRACKING_RELEASES.sum());
                        assertFalse(f.player.state.pendingRealLate.trackingReleasedToMainLate);
                        assertEquals(List.of(), effects);
                    } finally {
                        IslandEntityTracking.unregisterPlayerTracker(nether);
                        IslandEntityTracking.unregisterPlayerTracker(overworld);
                    }
                }));
            } finally {
                channel.finishAndReleaseAll();
            }
        } finally {
            closeAfterSelectedFailStop(f, selected[0]);
        }
    }

    /**
     * Pre-5 guard: the late slot enforces the snapshot's release. A released PendingLate whose
     * slot would no longer transfer to Main (no lifecycle cut here) fails stop before any
     * listener tick.
     */
    @Test
    void aLateSlotThatWouldLeaveTheReleasedMainTransferFailsStop() throws Exception {
        Fixture f = new Fixture();
        Throwable[] selected = new Throwable[1];
        try {
            var channel = new EmbeddedChannel();
            try {
                f.withIngressMain(() -> withTestClock(() -> {
                    long source = 100L;
                    MainClock.publishForTest(source, 0L, 50_000_000L);
                    f.bindWire(channel);
                    var effects = new ArrayList<String>();
                    ((TestListener) f.player.connection).tickBody = () -> effects.add("source L");
                    long transfers = AsyncIslandPlayerTicks.MAIN_LATE_TRANSFERS.sum();
                    f.onWorker(worker -> f.withCoordinatorClaim(worker, () -> {
                        f.publishEarly(source);
                        synchronized (f.player.state) {
                            f.player.state.pendingRealLate.trackingReleasedToMainLate = true;
                        }
                    }));
                    var failure = assertThrows(java.util.concurrent.ExecutionException.class,
                            () -> f.onWorker(worker -> f.withCoordinatorClaim(worker,
                                    () -> AsyncIslandPlayerTicks.runLate(f.island))));
                    selected[0] = failure.getCause();
                    assertEquals("A5 late slot left the Main transfer its tracking snapshot released",
                            rootCause(failure).getMessage());
                    assertEquals(List.of(), effects, "no listener tick ran");
                    assertEquals(transfers, AsyncIslandPlayerTicks.MAIN_LATE_TRANSFERS.sum());
                }));
            } finally {
                channel.finishAndReleaseAll();
            }
        } finally {
            closeAfterSelectedFailStop(f, selected[0]);
        }
    }

    /**
     * Pre-5 review finding 3: a same-level soft handoff off the island is a Main transfer, but
     * its tracker generation lives on and keeps its admitted cadence. If that cadence is
     * broken (here: the tracker left the island's set without being retired), the snapshot
     * must not take the transfer as a release; it fails stop before any listener tick.
     */
    @Test
    void aSoftHandoffWhoseLiveTrackerLostItsCadenceStillFailsStop() throws Exception {
        Fixture f = new Fixture();
        Throwable[] selected = new Throwable[1];
        try {
            var channel = new EmbeddedChannel();
            try {
                f.withIngressMain(() -> withTestClock(() -> {
                    long source = 100L;
                    MainClock.publishForTest(source, 0L, 50_000_000L);
                    f.bindWire(channel);
                    var effects = new ArrayList<String>();
                    ((TestListener) f.player.connection).tickBody = () -> effects.add("source L");
                    TestPlayerTracker tracker = f.admittedTracker(effects);
                    long releases = AsyncIslandPlayerTicks.LATE_TRACKING_RELEASES.sum();
                    long transfers = AsyncIslandPlayerTicks.MAIN_LATE_TRANSFERS.sum();
                    try {
                        f.onWorker(worker -> f.withCoordinatorClaim(worker, () -> {
                            f.publishEarly(source);
                            f.moveOffSource();
                            // The live generation leaves its cadence without a retirement.
                            synchronized (tracker) {
                                f.island.pendingEntityUpdates.remove(tracker);
                                tracker.fabrolia$setIslandTrackingOwner(null);
                            }
                        }));
                        synchronized (f.player.state) {
                            assertTrue(AsyncIslandPlayerTicks.lateSlotRouteLocked(
                                    f.player.state.pendingRealLate, f.island).mainLateTransfer(),
                                    "the late slot itself would transfer this turn to Main");
                        }
                        var failure = assertThrows(java.util.concurrent.ExecutionException.class,
                                () -> f.onWorker(worker -> f.withCoordinatorClaim(worker,
                                        () -> IslandEntityTracking.flush(f.runtime, f.island))));
                        selected[0] = failure.getCause();
                        String message = failure.getCause().getMessage();
                        assertTrue(message.startsWith(
                                "real-player late publication lost its admitted cadence: "), message);
                        assertTrue(message.contains(" liveTracker=true trackerState=0 binding=true "
                                + "boundTracker=this cadence=this trackerOwner=none member=false "
                                + "invalidated=true audited=true hard=false disconnect=false "
                                + "deferredDisconnect=false mainListenerMarker=false "
                                + "retiredGeneration=false"), message);
                        assertEquals(releases, AsyncIslandPlayerTicks.LATE_TRACKING_RELEASES.sum());
                        assertFalse(f.player.state.pendingRealLate.trackingReleasedToMainLate);
                        assertEquals(transfers, AsyncIslandPlayerTicks.MAIN_LATE_TRANSFERS.sum());
                        assertEquals(List.of(), effects, "no listener tick and no publication ran");
                    } finally {
                        IslandEntityTracking.unregisterPlayerTracker(tracker);
                    }
                }));
            } finally {
                channel.finishAndReleaseAll();
            }
        } finally {
            closeAfterSelectedFailStop(f, selected[0]);
        }
    }

    /**
     * Pre-5 review finding 3: the second proof that a bound generation ended is the binding's
     * own retirement receipt. A soft transfer off the island whose tracker was retired (and
     * replaced in the same level) is released like the hard cut, and Main runs the owed
     * listener tick once.
     */
    @Test
    void aSoftTransferWithARetiredGenerationReleasesTheTracker() throws Exception {
        try (Fixture f = new Fixture()) {
            var channel = new EmbeddedChannel();
            try {
                f.withIngressMain(() -> withTestClock(() -> {
                    long source = 100L;
                    MainClock.publishForTest(source, 0L, 50_000_000L);
                    f.bindWire(channel);
                    var effects = new ArrayList<String>();
                    ((TestListener) f.player.connection).tickBody = () -> effects.add("source L");
                    TestPlayerTracker old = f.admittedTracker(effects);
                    TestPlayerTracker successor = new TestPlayerTracker(f.player, null);
                    successor.onSend = () -> effects.add("successor publication");
                    long releases = AsyncIslandPlayerTicks.LATE_TRACKING_RELEASES.sum();
                    long transfers = AsyncIslandPlayerTicks.MAIN_LATE_TRANSFERS.sum();
                    try {
                        f.onWorker(worker -> f.withCoordinatorClaim(worker, () -> {
                            f.publishEarly(source);
                            f.moveOffSource();
                            f.replaceTrackerInSameLevel(old, successor);
                        }));
                        synchronized (f.player.state) {
                            assertFalse(f.player.state.hardLifecycleExitPending, "no hard cut");
                        }
                        f.onWorker(worker -> f.withCoordinatorClaim(worker,
                                () -> IslandEntityTracking.flush(f.runtime, f.island)));
                        assertEquals(releases + 1, AsyncIslandPlayerTicks.LATE_TRACKING_RELEASES.sum());
                        assertTrue(f.player.state.pendingRealLate.trackingReleasedToMainLate);
                        f.onWorker(worker -> f.withCoordinatorClaim(worker,
                                () -> AsyncIslandPlayerTicks.runLate(f.island)));
                        assertEquals(transfers + 1, AsyncIslandPlayerTicks.MAIN_LATE_TRANSFERS.sum());
                        assertEquals(List.of(), effects, "nothing ran on the source island");
                        f.drainPlayerWork();
                        assertEquals(IslandPlayerTurnSession.Phase.MAIN,
                                f.player.state.session.view().phase());
                        assertEquals(1, effects.stream().filter("source L"::equals).count(),
                                "the owed listener tick ran exactly once, on Main");
                        assertEquals(0, old.publications, "the retired generation never published");
                    } finally {
                        IslandEntityTracking.unregisterPlayerTracker(successor);
                        IslandEntityTracking.unregisterPlayerTracker(old);
                    }
                }));
            } finally {
                channel.finishAndReleaseAll();
            }
        }
    }

    /**
     * Another mod shows a player anew between the halves of their turn: it takes them out of the chunk
     * tracker and puts them back in the same level. Without a lifecycle cut the snapshot stopped the
     * server; now Main runs the owed listener tick, as after a change of dimension.
     */
    @Test
    void aModThatTracksAPlayerAnewBetweenTheHalvesHandsTheTurnToMain() throws Exception {
        try (Fixture f = new Fixture()) {
            var channel = new EmbeddedChannel();
            try {
                f.withIngressMain(() -> withTestClock(() -> withRealTestPlayer(f, () -> {
                    long source = 100L;
                    MainClock.publishForTest(source, 0L, 50_000_000L);
                    f.bindWire(channel);
                    var effects = new ArrayList<String>();
                    ((TestListener) f.player.connection).tickBody = () -> effects.add("source L");
                    TestPlayerTracker old = f.admittedTracker(effects);
                    TestPlayerTracker successor = new TestPlayerTracker(f.player, null);
                    long transfers = AsyncIslandPlayerTicks.MAIN_LATE_TRANSFERS.sum();
                    try {
                        f.onWorker(worker -> f.withCoordinatorClaim(worker, () -> {
                            f.publishEarly(source);
                            PlayerTrackerChange.run(f.player, () -> f.retireWithoutSuccessor(old));
                            PlayerTrackerChange.run(f.player,
                                    () -> IslandEntityTracking.registerPlayerTracker(successor));
                        }));
                        assertTrue(f.player.state.hardLifecycleExitPending);
                        assertEquals(0, f.player.state.lifecycleMutationBodyDepth, "both leases ended");
                        f.onWorker(worker -> f.withCoordinatorClaim(worker,
                                () -> IslandEntityTracking.flush(f.runtime, f.island)));
                        f.onWorker(worker -> f.withCoordinatorClaim(worker,
                                () -> AsyncIslandPlayerTicks.runLate(f.island)));
                        assertEquals(transfers + 1, AsyncIslandPlayerTicks.MAIN_LATE_TRANSFERS.sum());
                        assertEquals(List.of(), effects, "nothing ran on the source island");
                        f.drainPlayerWork();
                        assertEquals(IslandPlayerTurnSession.Phase.MAIN,
                                f.player.state.session.view().phase());
                        assertEquals(1, effects.stream().filter("source L"::equals).count(),
                                "the owed listener tick ran exactly once, on Main");
                        assertEquals(0, old.publications, "the retired generation never published");
                    } finally {
                        IslandEntityTracking.unregisterPlayerTracker(successor);
                        IslandEntityTracking.unregisterPlayerTracker(old);
                    }
                })));
            } finally {
                channel.finishAndReleaseAll();
            }
        }
    }

    /** A mod that adds a tracked player once more gets vanilla's exception, and the lease ends. */
    @Test
    void vanillasExceptionFromATrackerChangeReachesTheMod() throws Exception {
        try (Fixture f = new Fixture()) {
            f.withIngressMain(() -> withRealTestPlayer(f, () -> f.onWorker(worker -> f.withCoordinatorClaim(worker, () -> {
                RuntimeException vanilla = example.foreignmod.ForeignMod.exception("Entity is already tracked!");
                assertSame(vanilla, assertThrows(RuntimeException.class, () -> PlayerTrackerChange.run(f.player,
                        () -> { throw vanilla; })));
                assertEquals(0, f.player.state.lifecycleMutationBodyDepth);
            }))));
        }
    }

    /**
     * Pre-5 review finding 4: a hard exit that leaves the player without any self tracker (End
     * credits remove the player from the End without adding it to another level). The
     * snapshot used to skip such a PendingLate without counting it; now it is released like a
     * replaced tracker, and the late slot hands the turn to Main.
     */
    @Test
    void aHardExitWithoutASuccessorTrackerIsReleasedToTheMainTransfer() throws Exception {
        try (Fixture f = new Fixture()) {
            var channel = new EmbeddedChannel();
            try {
                f.withIngressMain(() -> withTestClock(() -> {
                    long source = 100L;
                    MainClock.publishForTest(source, 0L, 50_000_000L);
                    f.bindWire(channel);
                    var effects = new ArrayList<String>();
                    ((TestListener) f.player.connection).tickBody = () -> effects.add("source L");
                    TestPlayerTracker old = f.admittedTracker(effects);
                    long releases = AsyncIslandPlayerTicks.LATE_TRACKING_RELEASES.sum();
                    long transfers = AsyncIslandPlayerTicks.MAIN_LATE_TRANSFERS.sum();
                    try {
                        f.onWorker(worker -> f.withCoordinatorClaim(worker, () -> {
                            f.publishEarly(source);
                            AsyncIslandPlayerTicks.invalidateForLifecycleMutation(f.player,
                                    RegionalPlayerEntityTicksV2.LifecycleMutationKind.HARD_EXIT);
                            f.player.fabrolia$bumpPlayerLifecycleEpoch();
                            f.retireWithoutSuccessor(old);
                        }));
                        f.onWorker(worker -> f.withCoordinatorClaim(worker,
                                () -> IslandEntityTracking.flush(f.runtime, f.island)));
                        assertEquals(releases + 1, AsyncIslandPlayerTicks.LATE_TRACKING_RELEASES.sum(),
                                "the snapshot counted the release of the missing tracker");
                        assertTrue(f.player.state.pendingRealLate.trackingReleasedToMainLate);
                        f.onWorker(worker -> f.withCoordinatorClaim(worker,
                                () -> AsyncIslandPlayerTicks.runLate(f.island)));
                        assertEquals(transfers + 1, AsyncIslandPlayerTicks.MAIN_LATE_TRANSFERS.sum());
                        assertEquals(List.of(), effects, "nothing ran on the source island");
                        f.drainPlayerWork();
                        assertEquals(1, effects.stream().filter("source L"::equals).count(),
                                "the owed listener tick ran exactly once, on Main");
                        assertEquals(0, old.publications);
                    } finally {
                        IslandEntityTracking.unregisterPlayerTracker(old);
                    }
                }));
            } finally {
                channel.finishAndReleaseAll();
            }
        }
    }

    /**
     * Pre-5 review finding 4: a player without any self tracker and without a lifecycle cut.
     * The snapshot used to skip it, and the late slot then ran the listener tick before the
     * post-physics publication found the loss. Now the snapshot fails stop first.
     */
    @Test
    void aMissingTrackerWithoutALifecycleCutFailsStopBeforeTheListenerTick() throws Exception {
        Fixture f = new Fixture();
        Throwable[] selected = new Throwable[1];
        try {
            var channel = new EmbeddedChannel();
            try {
                f.withIngressMain(() -> withTestClock(() -> {
                    long source = 100L;
                    MainClock.publishForTest(source, 0L, 50_000_000L);
                    f.bindWire(channel);
                    var effects = new ArrayList<String>();
                    ((TestListener) f.player.connection).tickBody = () -> effects.add("source L");
                    TestPlayerTracker old = f.admittedTracker(effects);
                    long releases = AsyncIslandPlayerTicks.LATE_TRACKING_RELEASES.sum();
                    try {
                        f.onWorker(worker -> f.withCoordinatorClaim(worker, () -> {
                            f.publishEarly(source);
                            f.retireWithoutSuccessor(old);
                        }));
                        var failure = assertThrows(java.util.concurrent.ExecutionException.class,
                                () -> f.onWorker(worker -> f.withCoordinatorClaim(worker,
                                        () -> IslandEntityTracking.flush(f.runtime, f.island))));
                        selected[0] = failure.getCause();
                        String message = failure.getCause().getMessage();
                        assertTrue(message.startsWith(
                                "real-player late publication lost its admitted cadence: "
                                        + "player=test player phase=EARLY_DONE liveTracker=false "
                                        + "trackerState=none binding=false boundTracker=none "
                                        + "cadence=none trackerOwner=none member=false "
                                        + "invalidated=false audited=false hard=false "
                                        + "disconnect=false deferredDisconnect=false "
                                        + "mainListenerMarker=false retiredGeneration=true"), message);
                        assertEquals(releases, AsyncIslandPlayerTicks.LATE_TRACKING_RELEASES.sum());
                        assertFalse(f.player.state.pendingRealLate.trackingReleasedToMainLate);
                        assertEquals(List.of(), effects, "no listener tick ran");
                    } finally {
                        IslandEntityTracking.unregisterPlayerTracker(old);
                    }
                }));
            } finally {
                channel.finishAndReleaseAll();
            }
        } finally {
            closeAfterSelectedFailStop(f, selected[0]);
        }
    }

    /**
     * Pre-5 review finding 1 (run f264-p5cf-dpdhop250-p5m2-1): a synchronous disconnect inside a
     * fenced Main body between the halves is retained behind the island's entered late slot.
     * Main's entity tracking, reaching the player's self tracker before the island's flush, took
     * the retained disconnect for a teardown, detached the tracker, and the flush failed stop
     * with "real-player late publication lost its admitted cadence". Main's active-owner handoff
     * now asks {@code disconnectRetainedBehindIslandLateLocked}: true from the retention until the
     * island closes its late slot, false once that slot left the island. Here the slot leaves
     * through the Main transfer (a soft move off the island); the tests after this one drive
     * Main's route and reroute in the window that follows it (review p5cf finding 1).
     */
    @Test
    void aRetainedDisconnectLeavesTheTurnToItsIslandUntilItsLateSlotLeaves() throws Exception {
        try (Fixture f = new Fixture()) {
            var channel = new EmbeddedChannel();
            try {
                f.withIngressMain(() -> withTestClock(() -> {
                    long t = 100L;
                    MainClock.publishForTest(t, 0L, 50_000_000L);
                    Connection wire = f.bindWire(channel);
                    TestListener listener = (TestListener) f.player.connection;
                    var effects = new ArrayList<String>();
                    listener.tickBody = () -> effects.add("L");
                    listener.disconnectBody = () -> effects.add("disconnect");
                    TestPlayerTracker tracker = f.admittedTracker(effects);
                    var state = f.player.state;
                    var unparked = new java.util.concurrent.CountDownLatch(1);
                    var mainChecked = new java.util.concurrent.CountDownLatch(1);
                    try {
                        var worker = f.submitWorker(owner -> f.withCoordinatorClaim(owner, () -> {
                            var early = f.publishEarly(t);
                            effects.add("E");
                            f.moveOffSource();
                            synchronized (state) {
                                assertFalse(AsyncIslandPlayerTicks.disconnectRetainedBehindIslandLateLocked(state));
                            }
                            assertTrue(IslandCommands.routeFencedIslandBody(f.runtime, f.island,
                                    "retained disconnect test", () -> {
                                        wire.disconnect(new DisconnectionDetails(Component.literal("kicked")));
                                        wire.handleDisconnection();
                                        synchronized (state) {
                                            assertTrue(state.mainDisconnectPending);
                                            assertTrue(state.session.isAwaitingRealLate(early));
                                            assertTrue(AsyncIslandPlayerTicks
                                                    .disconnectRetainedBehindIslandLateLocked(state),
                                                    "the disconnect waits behind the island's late slot");
                                        }
                                        return true;
                                    }));
                            // The rest of the unit (its block entities) runs before the flush.
                            unparked.countDown();
                            assertTrue(mainChecked.await(5, TimeUnit.SECONDS));
                            IslandEntityTracking.flush(f.runtime, f.island);
                            assertSame(f.island, tracker.fabrolia$islandTrackingOwner(),
                                    "the island kept the tracker on its cadence through the flush");
                            AsyncIslandPlayerTicks.runLate(f.island);
                            assertEquals(early.turnToken(), state.session.view().ledger().lastTerminalToken());
                            synchronized (state) {
                                assertFalse(AsyncIslandPlayerTicks.disconnectRetainedBehindIslandLateLocked(state),
                                        "the late slot left the island; the island no longer owns the turn");
                            }
                        }));
                        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                        while (!IslandCommands.hasRoutedPending() && !worker.isDone()
                                && System.nanoTime() < deadline) {
                            Thread.onSpinWait();
                        }
                        if (worker.isDone()) worker.get(5, TimeUnit.SECONDS);
                        IslandCommands.drainRoutedBatch();
                        assertTrue(unparked.await(5, TimeUnit.SECONDS));
                        synchronized (state) {
                            // Main's view between the island's unpark and its flush.
                            assertTrue(AsyncIslandPlayerTicks.disconnectRetainedBehindIslandLateLocked(state));
                        }
                        mainChecked.countDown();
                        worker.get(5, TimeUnit.SECONDS);

                        f.drainPlayerWork();
                        assertEquals(List.of("E", "disconnect"), effects,
                                "the closed channel skipped the owed listener tick; teardown ran once after it");
                        assertEquals(IslandPlayerTurnSession.Phase.DISCONNECTED, state.session.view().phase());
                        synchronized (state) {
                            assertFalse(AsyncIslandPlayerTicks.disconnectRetainedBehindIslandLateLocked(state));
                        }
                    } finally {
                        mainChecked.countDown();
                        IslandEntityTracking.unregisterPlayerTracker(tracker);
                    }
                }));
            } finally {
                channel.finishAndReleaseAll();
            }
        }
    }

    /** A lifecycle cut that a routed Main body (a cart's command) makes between the halves. */
    enum BetweenHalvesCut {
        /** A mount, a dismount or a /tp within the island: SOFT_HANDOFF, the player stays on it. */
        SOFT_ON_ISLAND,
        /** A same-level /tp into a chunk that no island owns. */
        SOFT_OFF_ISLAND,
        /** ServerPlayer.die: the DEATH edge; the player stays in place. */
        DEATH
    }

    private static void cutBetweenHalves(Fixture f, BetweenHalvesCut cut) {
        try {
            switch (cut) {
                case SOFT_ON_ISLAND -> {
                    AsyncIslandPlayerTicks.invalidateForLifecycleMutation(
                            f.player, RegionalPlayerEntityTicksV2.LifecycleMutationKind.SOFT_HANDOFF);
                    f.player.fabrolia$bumpPlayerLifecycleEpoch();
                }
                case SOFT_OFF_ISLAND -> f.moveOffSource();
                case DEATH -> {
                    f.player.dead = true;
                    AsyncIslandPlayerTicks.invalidateForLifecycleMutation(
                            f.player, RegionalPlayerEntityTicksV2.LifecycleMutationKind.DEATH);
                    f.player.fabrolia$bumpPlayerLifecycleEpoch();
                }
            }
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * The window of review finding 1 (p5cf): the island's early half, then one routed Main
     * body that makes a non-retiring cut and a synchronous physical disconnect (in either
     * order), then the island's flush and late slot. The disconnect is retained behind that
     * slot, the cut sends the slot to the Main transfer. Returns on Main before Main polls
     * any task. {@code channelStaysOpen}: the disconnect callback ran with the channel still
     * open (a mod calling onDisconnect itself), so the slot queues the owed listener tick
     * and closes into MAIN_HANDOFF; otherwise it skips that tick and closes to ISLAND_READY.
     */
    private static void retainDisconnectAcrossALateTransfer(Fixture f, Connection wire,
            BetweenHalvesCut cut, boolean disconnectFirst, boolean channelStaysOpen)
            throws Exception {
        long t = 100L;
        MainClock.publishForTest(t, 0L, 50_000_000L);
        var state = f.player.state;
        long transfers = AsyncIslandPlayerTicks.MAIN_LATE_TRANSFERS.sum();
        var worker = f.submitWorker(owner -> f.withCoordinatorClaim(owner, () -> {
            var early = f.publishEarly(t);
            assertTrue(IslandCommands.routeFencedIslandBody(f.runtime, f.island,
                    "retained disconnect with a cut", () -> {
                        if (!disconnectFirst) cutBetweenHalves(f, cut);
                        if (channelStaysOpen) {
                            f.player.connection.onDisconnect(
                                    new DisconnectionDetails(Component.literal("kicked")));
                        } else {
                            wire.disconnect(new DisconnectionDetails(Component.literal("kicked")));
                            wire.handleDisconnection();
                        }
                        if (disconnectFirst) cutBetweenHalves(f, cut);
                        synchronized (state) {
                            assertTrue(state.session.isAwaitingRealLate(early));
                            assertTrue(AsyncIslandPlayerTicks
                                    .disconnectRetainedBehindIslandLateLocked(state));
                        }
                        return true;
                    }));
            IslandEntityTracking.flush(f.runtime, f.island);
            AsyncIslandPlayerTicks.runLate(f.island);
            assertEquals(early.turnToken(), state.session.view().ledger().lastTerminalToken());
        }));
        drainRoutedUntilDone(worker);
        assertEquals(transfers + 1, AsyncIslandPlayerTicks.MAIN_LATE_TRANSFERS.sum(),
                "the cut sent the late slot to the Main transfer");
        synchronized (state) {
            assertTrue(state.mainDisconnectPending);
            assertFalse(AsyncIslandPlayerTicks.disconnectRetainedBehindIslandLateLocked(state),
                    "the late slot left the island: the retained predicate no longer holds");
        }
        assertEquals(channelStaysOpen ? IslandPlayerTurnSession.Phase.MAIN_HANDOFF
                        : IslandPlayerTurnSession.Phase.ISLAND_READY,
                state.session.view().phase());
    }

    private static void drainRoutedUntilDone(CompletableFuture<Void> worker) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!worker.isDone() && System.nanoTime() < deadline) {
            if (IslandCommands.hasRoutedPending()) IslandCommands.drainRoutedBatch();
            Thread.onSpinWait();
        }
        worker.get(5, TimeUnit.SECONDS);
    }

    /** Runs Main's player work one task at a time, up to the handoff closer publishing MAIN. */
    private static void runUntilTheCloserReachesMain(Fixture f) {
        for (int i = 0; i < 16; i++) {
            if (f.player.state.session.view().phase() == IslandPlayerTurnSession.Phase.MAIN) return;
            TickTask task = f.mainTasks.poll();
            if (task != null) task.run();
            else if (!RegionScheduler.drainReadyMainSyncTicks()) break;
        }
        assertEquals(IslandPlayerTurnSession.Phase.MAIN, f.player.state.session.view().phase());
    }

    /** vanilla PlayerList.remove -> ChunkMap.removeEntity: the remove packet, then retirement. */
    private static void removeAsChunkMapDoes(TestPlayerTracker tracker, List<String> effects) {
        effects.add("remove");
        synchronized (tracker) {
            tracker.trackingState = IslandTrackedEntityAccess.TRACKING_RETIRED;
            IslandEntityTracking.retire(tracker);
        }
    }

    /** Main's ChunkMap.sendEntityChanges reaching this tracker: the exact route decision. */
    private static IslandEntityTracking.Route mainRoute(Fixture f, TestPlayerTracker tracker) {
        synchronized (tracker) {
            return IslandEntityTracking.route(tracker, f.player);
        }
    }

    /** A topology rebuild on Main that leaves the player's chunk without an island. */
    private static void rerouteIntoAGap(Fixture f, TestPlayerTracker tracker) throws Exception {
        f.position(128, 0, f.source.gridKey);
        assertTrue(IslandCommands.quiesceAllExcept(null));
        try {
            IslandEntityTracking.reroute(f.runtime, tracker);
        } finally {
            IslandCommands.releaseAllExcept();
        }
    }

    /** The retained-disconnect shield holds, and the call it stopped took the tracker off every cadence. */
    private static void assertShielded(Fixture f, TestPlayerTracker tracker) {
        assertNull(tracker.fabrolia$islandTrackingOwner(), "the tracker left the island's cadence");
        assertFalse(f.island.pendingEntityUpdates.contains(tracker));
        synchronized (tracker) {
            synchronized (f.player.state) {
                assertTrue(AsyncIslandPlayerTicks.retainedDisconnectShieldsLocked(f.player.state, tracker),
                        "the shield holds until the disconnect body retires the tracker");
            }
        }
    }

    /**
     * Review finding 1 (p5cf): a retained physical disconnect plus a non-retiring cut between
     * the halves sends the late slot to the Main transfer, which used to leave the self tracker
     * on the island without the island close's shield. Main's route then detached it and
     * published the disconnected player on Main (an entity update before the remove packet).
     * Now the retained-disconnect shield stops that route.
     */
    @ParameterizedTest
    @CsvSource({"SOFT_ON_ISLAND,false", "SOFT_OFF_ISLAND,false", "DEATH,false",
            "SOFT_ON_ISLAND,true", "SOFT_OFF_ISLAND,true", "DEATH,true"})
    void mainRoutingAfterARetainedDisconnectsLateTransferPublishesNothing(
            BetweenHalvesCut cut, boolean disconnectFirst) throws Exception {
        AsyncIslandPlayerTicks.classifyAsRealPlayerForTest(TestPlayer.class);
        try (Fixture f = new Fixture()) {
            var channel = new EmbeddedChannel();
            try {
                f.withIngressMain(() -> withTestClock(() -> {
                    Connection wire = f.bindWire(channel);
                    TestListener listener = (TestListener) f.player.connection;
                    var effects = new ArrayList<String>();
                    TestPlayerTracker tracker = f.admittedTracker(effects);
                    listener.tickBody = () -> effects.add("L");
                    listener.disconnectBody = () -> removeAsChunkMapDoes(tracker, effects);
                    try {
                        retainDisconnectAcrossALateTransfer(f, wire, cut, disconnectFirst, false);
                        assertEquals(IslandEntityTracking.Route.DROP, mainRoute(f, tracker),
                                "Main publishes nothing for a player whose disconnect is retained");
                        assertShielded(f, tracker);
                        f.drainPlayerWork();
                        assertEquals(List.of("remove"), effects,
                                "no entity update, the closed channel skipped the listener tick, one removal");
                        assertEquals(IslandPlayerTurnSession.Phase.DISCONNECTED,
                                f.player.state.session.view().phase());
                    } finally {
                        IslandEntityTracking.unregisterPlayerTracker(tracker);
                    }
                }));
            } finally {
                channel.finishAndReleaseAll();
            }
        } finally {
            AsyncIslandPlayerTicks.classifyAsRealPlayerForTest(null);
        }
    }

    /**
     * Review finding 1 (p5cf), the crash: RegionizedServer rebuilds right after the routed
     * drain, with no task poll in between. Rerouting the unshielded tracker into a chunk
     * without an island failed stop with "A5 topology-gap handoff lost its exact
     * player/session binding: mainDisconnectPending ...". The shield keeps reroute away.
     */
    @ParameterizedTest
    @ValueSource(strings = {"SOFT_ON_ISLAND", "SOFT_OFF_ISLAND", "DEATH"})
    void aRebuildAfterARetainedDisconnectsLateTransferKeepsTheShield(BetweenHalvesCut cut)
            throws Exception {
        AsyncIslandPlayerTicks.classifyAsRealPlayerForTest(TestPlayer.class);
        try (Fixture f = new Fixture()) {
            var channel = new EmbeddedChannel();
            try {
                f.withIngressMain(() -> withTestClock(() -> {
                    Connection wire = f.bindWire(channel);
                    TestListener listener = (TestListener) f.player.connection;
                    var effects = new ArrayList<String>();
                    TestPlayerTracker tracker = f.admittedTracker(effects);
                    listener.tickBody = () -> effects.add("L");
                    listener.disconnectBody = () -> removeAsChunkMapDoes(tracker, effects);
                    try {
                        retainDisconnectAcrossALateTransfer(f, wire, cut, false, false);
                        rerouteIntoAGap(f, tracker);
                        assertShielded(f, tracker);
                        assertEquals(IslandEntityTracking.Route.DROP, mainRoute(f, tracker));
                        f.drainPlayerWork();
                        assertEquals(List.of("remove"), effects);
                        assertEquals(IslandPlayerTurnSession.Phase.DISCONNECTED,
                                f.player.state.session.view().phase());
                    } finally {
                        IslandEntityTracking.unregisterPlayerTracker(tracker);
                    }
                }));
            } finally {
                channel.finishAndReleaseAll();
            }
        } finally {
            AsyncIslandPlayerTicks.classifyAsRealPlayerForTest(null);
        }
    }

    /**
     * Review finding 1 (p5cf), MAIN_HANDOFF: the channel was still open at the late slot, so
     * the transfer queued the owed listener tick and closed into MAIN_HANDOFF. The shield must
     * hold there, through the closer into MAIN, until the retained disconnect body runs after
     * the replayed listener tick.
     */
    @ParameterizedTest
    @ValueSource(strings = {"SOFT_ON_ISLAND", "SOFT_OFF_ISLAND", "DEATH"})
    void aRetainedDisconnectsMainHandoffStaysShieldedUntilItsBodyRuns(BetweenHalvesCut cut)
            throws Exception {
        AsyncIslandPlayerTicks.classifyAsRealPlayerForTest(TestPlayer.class);
        try (Fixture f = new Fixture()) {
            var channel = new EmbeddedChannel();
            try {
                f.withIngressMain(() -> withTestClock(() -> {
                    Connection wire = f.bindWire(channel);
                    TestListener listener = (TestListener) f.player.connection;
                    var effects = new ArrayList<String>();
                    TestPlayerTracker tracker = f.admittedTracker(effects);
                    listener.tickBody = () -> effects.add("L");
                    listener.disconnectBody = () -> removeAsChunkMapDoes(tracker, effects);
                    try {
                        retainDisconnectAcrossALateTransfer(f, wire, cut, false, true);
                        assertEquals(IslandEntityTracking.Route.DROP, mainRoute(f, tracker));
                        rerouteIntoAGap(f, tracker);
                        assertShielded(f, tracker);
                        // The handoff closer alone: MAIN, the listener tick not yet replayed.
                        runUntilTheCloserReachesMain(f);
                        assertEquals(List.of(), effects);
                        assertEquals(IslandEntityTracking.Route.DROP, mainRoute(f, tracker),
                                "the shield outlives the closer while the disconnect is retained");
                        f.drainPlayerWork();
                        assertEquals(List.of("L", "remove"), effects,
                                "the owed listener tick, then one removal; no entity update");
                        assertEquals(IslandPlayerTurnSession.Phase.DISCONNECTED,
                                f.player.state.session.view().phase());
                    } finally {
                        IslandEntityTracking.unregisterPlayerTracker(tracker);
                    }
                }));
            } finally {
                channel.finishAndReleaseAll();
            }
        } finally {
            AsyncIslandPlayerTicks.classifyAsRealPlayerForTest(null);
        }
    }

    /**
     * Review finding 1 (p5cf), the other MAIN_HANDOFF shape: a same-level /tp off the island
     * between the halves transferred the late slot (the owed listener tick is queued), then a
     * physical disconnect reaches Main (a socket close in Main's connection loop, or a routed
     * body) and is retained behind that queued tick (the {@code transferred} branch). Main must
     * publish nothing for the player from then on, in MAIN_HANDOFF and, after the closer, in
     * MAIN. Only a cut off the island transfers without a disconnect: on the island, a soft cut
     * or a death keeps the listener tick on the island and queues no tick.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aDisconnectRetainedBehindATransferredListenerTickIsShielded(boolean closerFirst)
            throws Exception {
        AsyncIslandPlayerTicks.classifyAsRealPlayerForTest(TestPlayer.class);
        try (Fixture f = new Fixture()) {
            var channel = new EmbeddedChannel();
            try {
                f.withIngressMain(() -> withTestClock(() -> {
                    long t = 100L;
                    MainClock.publishForTest(t, 0L, 50_000_000L);
                    Connection wire = f.bindWire(channel);
                    TestListener listener = (TestListener) f.player.connection;
                    var effects = new ArrayList<String>();
                    TestPlayerTracker tracker = f.admittedTracker(effects);
                    listener.tickBody = () -> effects.add("L");
                    listener.disconnectBody = () -> removeAsChunkMapDoes(tracker, effects);
                    var state = f.player.state;
                    try {
                        var worker = f.submitWorker(owner -> f.withCoordinatorClaim(owner, () -> {
                            f.publishEarly(t);
                            assertTrue(IslandCommands.routeFencedIslandBody(f.runtime, f.island,
                                    "tp off the island between the halves", () -> {
                                        cutBetweenHalves(f, BetweenHalvesCut.SOFT_OFF_ISLAND);
                                        return true;
                                    }));
                            IslandEntityTracking.flush(f.runtime, f.island);
                            AsyncIslandPlayerTicks.runLate(f.island);
                        }));
                        drainRoutedUntilDone(worker);
                        assertEquals(IslandPlayerTurnSession.Phase.MAIN_HANDOFF,
                                state.session.view().phase());
                        if (closerFirst) {
                            runUntilTheCloserReachesMain(f);
                            assertEquals(List.of(), effects, "the queued listener tick has not run");
                        }
                        wire.disconnect(new DisconnectionDetails(Component.literal("kicked")));
                        wire.handleDisconnection();
                        synchronized (state) {
                            assertTrue(state.mainDisconnectPending);
                            assertNotNull(state.deferredPhysicalDisconnect,
                                    "retained behind the queued listener tick");
                        }
                        long stops = AsyncIslandPlayerTicks.RETAINED_DISCONNECT_SHIELD_STOPS.sum();
                        assertEquals(IslandEntityTracking.Route.DROP, mainRoute(f, tracker));
                        assertEquals(stops + 1, AsyncIslandPlayerTicks.RETAINED_DISCONNECT_SHIELD_STOPS.sum(),
                                "the shield stopped Main's route");
                        rerouteIntoAGap(f, tracker);
                        assertShielded(f, tracker);
                        f.drainPlayerWork();
                        assertEquals(List.of("L", "remove"), effects,
                                "the owed listener tick, then one removal; no entity update");
                        assertEquals(IslandPlayerTurnSession.Phase.DISCONNECTED,
                                state.session.view().phase());
                    } finally {
                        IslandEntityTracking.unregisterPlayerTracker(tracker);
                    }
                }));
            } finally {
                channel.finishAndReleaseAll();
            }
        } finally {
            AsyncIslandPlayerTicks.classifyAsRealPlayerForTest(null);
        }
    }

    /**
     * Round-3 seam finding 2: {@code /stop} with a disconnect retained behind a transferred
     * listener tick. {@code RegionScheduler.stop} drains its own Main lanes but not the server
     * queue, where the transferred tick's ingress task and, once that ran, the retained body
     * wait; vanilla's {@code stopServer} pumps that queue only while chunks still have work, and
     * the shutdown disconnect does not call {@code onDisconnect} again for a handled
     * connection. The stop settling (PlayerList.removeAllForShutdown head) must finish both, in
     * queue order: the owed listener tick, then the one removal. {@code lateReplayed}: the tick
     * already ran before the stop and the retained body is the queued task.
     */
    @ParameterizedTest
    @CsvSource({"false,false", "true,false", "true,true"})
    void theStopFinishesADisconnectRetainedBehindATransferredListenerTick(boolean closerFirst,
                                                                          boolean lateReplayed)
            throws Exception {
        AsyncIslandPlayerTicks.classifyAsRealPlayerForTest(TestPlayer.class);
        try (Fixture f = new Fixture()) {
            var channel = new EmbeddedChannel();
            try {
                f.withIngressMain(() -> withTestClock(() -> {
                    long t = 100L;
                    MainClock.publishForTest(t, 0L, 50_000_000L);
                    Connection wire = f.bindWire(channel);
                    TestListener listener = (TestListener) f.player.connection;
                    var effects = new ArrayList<String>();
                    TestPlayerTracker tracker = f.admittedTracker(effects);
                    listener.tickBody = () -> effects.add("L");
                    listener.disconnectBody = () -> removeAsChunkMapDoes(tracker, effects);
                    var state = f.player.state;
                    MinecraftServer server = f.level.getServer();
                    try {
                        var worker = f.submitWorker(owner -> f.withCoordinatorClaim(owner, () -> {
                            f.publishEarly(t);
                            assertTrue(IslandCommands.routeFencedIslandBody(f.runtime, f.island,
                                    "tp off the island between the halves", () -> {
                                        cutBetweenHalves(f, BetweenHalvesCut.SOFT_OFF_ISLAND);
                                        return true;
                                    }));
                            IslandEntityTracking.flush(f.runtime, f.island);
                            AsyncIslandPlayerTicks.runLate(f.island);
                        }));
                        drainRoutedUntilDone(worker);
                        if (closerFirst) runUntilTheCloserReachesMain(f);
                        wire.disconnect(new DisconnectionDetails(Component.literal("kicked")));
                        wire.handleDisconnection();
                        synchronized (state) {
                            assertNotNull(state.deferredPhysicalDisconnect,
                                    "retained behind the queued listener tick");
                        }
                        if (lateReplayed) {
                            for (int i = 0; i < 16 && effects.isEmpty(); i++) {
                                TickTask task = f.mainTasks.poll();
                                if (task == null) break;
                                task.run();
                            }
                            assertEquals(List.of("L"), effects, "the owed tick ran before the stop");
                            synchronized (state) {
                                assertNull(state.pendingRealLate);
                                assertNotNull(state.deferredPhysicalDisconnect, "its body is the queued task");
                            }
                        }
                        // RegionScheduler.stop: its own Main lanes drain, then the runtime goes dark.
                        while (RegionScheduler.drainMainSyncTicks()) {
                            // one root may publish another
                        }
                        Object pool = get(RegionScheduler.class, null, "pool");
                        set(RegionScheduler.class, null, "pool", null);
                        set(RegionScheduler.class, null, "active", false);
                        f.levels.remove(f.level, f.runtime);
                        // Round-4 review F1 / F3: unrelated work in the same queue stays untouched.
                        var spins = new java.util.concurrent.atomic.AtomicInteger();
                        Runnable[] requeue = new Runnable[1];
                        requeue[0] = () -> {
                            spins.incrementAndGet();
                            f.mainTasks.add(new TickTask(0, requeue[0]));
                        };
                        TickTask unrelated = new TickTask(0, requeue[0]);
                        f.mainTasks.add(unrelated);
                        try {
                            set(MinecraftServer.class, server, "tickRateManager",
                                    unsafe().allocateInstance(net.minecraft.server.ServerTickRateManager.class));
                            ReconfigurationDeparture.settleAtServerStop(server, List.of(listener));
                            assertEquals(0, spins.get(), "no unrelated queued task ran at the stop");
                            assertTrue(f.mainTasks.remove(unrelated));
                            assertEquals(List.of("L", "remove"), effects,
                                    "the owed listener tick, then the one removal, at the stop");
                            assertEquals(IslandPlayerTurnSession.Phase.DISCONNECTED,
                                    state.session.view().phase());
                            synchronized (state) {
                                assertNull(state.deferredPhysicalDisconnect);
                                assertNull(state.pendingRealLate);
                            }
                        } finally {
                            f.levels.put(f.level, f.runtime);
                            set(RegionScheduler.class, null, "active", true);
                            set(RegionScheduler.class, null, "pool", pool);
                        }
                        f.drainPlayerWork();
                        assertEquals(List.of("L", "remove"), effects, "nothing ran twice");
                    } finally {
                        IslandEntityTracking.unregisterPlayerTracker(tracker);
                    }
                }));
            } finally {
                channel.finishAndReleaseAll();
            }
        } finally {
            AsyncIslandPlayerTicks.classifyAsRealPlayerForTest(null);
        }
    }

    /**
     * Seam finding 2A: a departure parked behind a late half handed to Main at {@code /stop}.
     * The stop settling closes that late half from A5's own queued ingress task, so the
     * departure runs after the owed listener tick instead of being dropped.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theStopRunsADepartureParkedBehindATransferredLateHalf(boolean closerFirst) throws Exception {
        AsyncIslandPlayerTicks.classifyAsRealPlayerForTest(TestPlayer.class);
        try (Fixture f = new Fixture()) {
            var channel = new EmbeddedChannel();
            try {
                f.withIngressMain(() -> withTestClock(() -> {
                    long t = 100L;
                    MainClock.publishForTest(t, 0L, 50_000_000L);
                    f.bindWire(channel);
                    TestListener listener = (TestListener) f.player.connection;
                    var effects = new ArrayList<String>();
                    TestPlayerTracker tracker = f.admittedTracker(effects);
                    listener.tickBody = () -> effects.add("L");
                    MinecraftServer server = f.level.getServer();
                    try {
                        var worker = f.submitWorker(owner -> f.withCoordinatorClaim(owner, () -> {
                            f.publishEarly(t);
                            assertTrue(IslandCommands.routeFencedIslandBody(f.runtime, f.island,
                                    "tp off the island between the halves", () -> {
                                        cutBetweenHalves(f, BetweenHalvesCut.SOFT_OFF_ISLAND);
                                        return true;
                                    }));
                            IslandEntityTracking.flush(f.runtime, f.island);
                            AsyncIslandPlayerTicks.runLate(f.island);
                        }));
                        drainRoutedUntilDone(worker);
                        if (closerFirst) runUntilTheCloserReachesMain(f);
                        while (RegionScheduler.drainMainSyncTicks()) {
                            // RegionScheduler.stop drains its own Main lanes
                        }
                        Object pool = get(RegionScheduler.class, null, "pool");
                        set(RegionScheduler.class, null, "pool", null);
                        set(RegionScheduler.class, null, "active", false);
                        f.levels.remove(f.level, f.runtime);
                        try {
                            set(MinecraftServer.class, server, "tickRateManager",
                                    unsafe().allocateInstance(net.minecraft.server.ServerTickRateManager.class));
                            ReconfigurationDeparture.run(server, listener, () -> effects.add("departure"),
                                    current -> List.of());
                            assertEquals(List.of(), effects, "parked behind the late half");
                            ReconfigurationDeparture.settleAtServerStop(server, List.of(listener));
                            assertEquals(List.of("L", "departure"), effects,
                                    "the owed listener tick closes the turn, then the departure runs");
                        } finally {
                            ReconfigurationDeparture.forgetAtServerStop(server);
                            f.levels.put(f.level, f.runtime);
                            set(RegionScheduler.class, null, "active", true);
                            set(RegionScheduler.class, null, "pool", pool);
                        }
                        f.drainPlayerWork();
                        assertEquals(List.of("L", "departure"), effects, "nothing ran twice");
                    } finally {
                        IslandEntityTracking.unregisterPlayerTracker(tracker);
                    }
                }));
            } finally {
                channel.finishAndReleaseAll();
            }
        } finally {
            AsyncIslandPlayerTicks.classifyAsRealPlayerForTest(null);
        }
    }

    /**
     * Review p5ob3d finding 1: the player's own chat command waits in its FIFO ahead of the late
     * half handed to Main ({@code tryHandleChat} queued it during the turn, a cut then moved the
     * late half to Main behind it) when {@code /stop} comes. Vanilla runs that tick before a command
     * sent during it, and runs the command only from the stop's save loop after the player was
     * removed, or never. The stop settling must close the late half without running the command:
     * the owed listener tick, then the one removal (a disconnect retained before the stop, or the
     * shutdown disconnect of a player still online, which must not be retained). The command's
     * queued task then finds its marker captured by the disconnect and runs once if vanilla pumps
     * the queue. {@code ingressRan}: the ingress task already ran before the stop and stopped at the
     * command marker, so no ingress task is installed at the stop.
     * <p>Review p5ob3d finding 2: the settling runs through {@code settleAtServerStop(MinecraftServer)},
     * which gathers the player list and the game listeners of open connections; a kicked player is
     * reachable only through its connection here (not in the player list). The packet processor is
     * closed as {@code stopServer} closes it first: a play packet queued ahead of the late half
     * retires without its handler.
     */
    @ParameterizedTest
    @CsvSource({"false,false,false", "true,false,false", "true,true,false",
            "false,false,true", "true,false,true", "true,true,true"})
    void theStopClosesALateHalfQueuedBehindThePlayersOwnCommand(boolean closerFirst, boolean ingressRan,
                                                                boolean kickedBefore) throws Exception {
        AsyncIslandPlayerTicks.classifyAsRealPlayerForTest(TestPlayer.class);
        try (Fixture f = new Fixture()) {
            var channel = new EmbeddedChannel();
            try {
                f.withIngressMain(() -> withTestClock(() -> {
                    long t = 100L;
                    MainClock.publishForTest(t, 0L, 50_000_000L);
                    Connection wire = f.bindWire(channel);
                    TestListener listener = (TestListener) f.player.connection;
                    var effects = new ArrayList<String>();
                    TestPlayerTracker tracker = f.admittedTracker(effects);
                    listener.tickBody = () -> effects.add("L");
                    listener.disconnectBody = () -> removeAsChunkMapDoes(tracker, effects);
                    listener.keepAliveBody = () -> effects.add("keepalive");
                    var state = f.player.state;
                    MinecraftServer server = f.level.getServer();
                    var capture = AsyncIslandPacketContinuations.ContinuationOwner.class.getDeclaredConstructor(
                            ServerGamePacketListenerImpl.class, ServerPlayer.class,
                            AsyncIslandPlayerTicks.PlayerState.class, ServerLevel.class, RegionizedServer.class,
                            long.class);
                    capture.setAccessible(true);
                    Runnable[] command = new Runnable[1];
                    try {
                        var worker = f.submitWorker(owner -> f.withCoordinatorClaim(owner, () -> {
                            f.publishEarly(t);
                            // tryHandleChat during the turn: the marker enters the FIFO, the
                            // returned task takes vanilla's server.execute slot.
                            command[0] = AsyncIslandPacketContinuations.enqueueMainCommand(
                                    capture.newInstance(listener, f.player, state, f.level, f.runtime,
                                            f.player.fabrolia$playerLifecycleEpoch()),
                                    "chat command", () -> effects.add("command"));
                            assertNotNull(command[0]);
                            // A later play packet waits behind the command in the same FIFO.
                            assertTrue(AsyncIslandPlayerTicks.enqueuePacket(new ServerboundKeepAlivePacket(7L), listener));
                            assertTrue(IslandCommands.routeFencedIslandBody(f.runtime, f.island,
                                    "tp off the island between the halves", () -> {
                                        cutBetweenHalves(f, BetweenHalvesCut.SOFT_OFF_ISLAND);
                                        return true;
                                    }));
                            IslandEntityTracking.flush(f.runtime, f.island);
                            AsyncIslandPlayerTicks.runLate(f.island);
                        }));
                        drainRoutedUntilDone(worker);
                        if (closerFirst) runUntilTheCloserReachesMain(f);
                        if (ingressRan) {
                            for (int i = 0; i < 16 && state.queuedIngressTask != null; i++) {
                                TickTask task = f.mainTasks.poll();
                                if (task == null) break;
                                task.run();
                            }
                            synchronized (state) {
                                assertNull(state.queuedIngressTask, "the ingress task stopped at the command");
                            }
                            assertEquals(List.of(), effects);
                        }
                        synchronized (state) {
                            var pending = state.pendingRealLate;
                            assertNotNull(pending);
                            assertNotNull(pending.mainListenerMarker);
                            assertTrue(AsyncIslandPacketContinuations.isMainCommandPacket(
                                    state.mainIngress.peekFirst().packet()), "the command is ahead");
                            assertTrue(state.mainIngress.contains(pending.mainListenerMarker),
                                    "the late half waits behind it");
                            assertTrue(state.mainIngress.stream().anyMatch(
                                    inbound -> inbound.packet() instanceof ServerboundKeepAlivePacket),
                                    "the play packet waits too");
                        }
                        if (kickedBefore) {
                            wire.disconnect(new DisconnectionDetails(Component.literal("kicked")));
                            wire.handleDisconnection();
                            synchronized (state) {
                                assertNotNull(state.deferredPhysicalDisconnect,
                                        "retained behind the queued listener tick");
                            }
                        }
                        // stopServer: the packet processor closes, RegionScheduler.stop drains its
                        // own Main lanes and the runtime goes dark.
                        ((TestPacketProcessor) server.packetProcessor()).closed = true;
                        while (RegionScheduler.drainMainSyncTicks()) {
                            // one root may publish another
                        }
                        Object pool = get(RegionScheduler.class, null, "pool");
                        set(RegionScheduler.class, null, "pool", null);
                        set(RegionScheduler.class, null, "active", false);
                        f.levels.remove(f.level, f.runtime);
                        var spins = new java.util.concurrent.atomic.AtomicInteger();
                        Runnable[] requeue = new Runnable[1];
                        requeue[0] = () -> {
                            spins.incrementAndGet();
                            f.mainTasks.add(new TickTask(0, requeue[0]));
                        };
                        TickTask unrelated = new TickTask(0, requeue[0]);
                        f.mainTasks.add(unrelated);
                        // The command's own server.execute slot, still queued at the stop.
                        f.mainTasks.add(new TickTask(0, command[0]));
                        try {
                            if (closerFirst && !ingressRan) {
                                assertNoCommandMoveWhileAnEntityOrdinalHoldsTheFifo(state, listener);
                            }
                            set(MinecraftServer.class, server, "tickRateManager",
                                    unsafe().allocateInstance(net.minecraft.server.ServerTickRateManager.class));
                            exposeAtStop(server, kickedBefore ? List.of() : List.of(f.player), List.of(wire));
                            ReconfigurationDeparture.settleAtServerStop(server);
                            assertEquals(0, spins.get(), "no queued task ran at the stop");
                            assertTrue(f.mainTasks.remove(unrelated));
                            synchronized (state) {
                                assertNull(state.pendingRealLate, "the late half closed at the stop");
                                assertNull(state.deferredPhysicalDisconnect);
                            }
                            if (kickedBefore) {
                                assertEquals(List.of("L", "remove"), effects,
                                        "the owed listener tick, then the one removal, at the stop");
                            } else {
                                assertEquals(List.of("L"), effects, "the owed listener tick, no command");
                                // PlayerList.removeAllForShutdown: the shutdown disconnect.
                                wire.disconnect(new DisconnectionDetails(Component.literal("stop")));
                                wire.handleDisconnection();
                                synchronized (state) {
                                    assertNull(state.deferredPhysicalDisconnect, "not retained");
                                }
                                assertEquals(List.of("L", "remove"), effects, "removed inside removeAllForShutdown");
                            }
                            assertEquals(IslandPlayerTurnSession.Phase.DISCONNECTED,
                                    state.session.view().phase());
                            // Vanilla's save loop may pump the queue: the command runs once, after removal.
                            for (TickTask task; (task = f.mainTasks.poll()) != null;) task.run();
                            assertEquals(List.of("L", "remove", "command"), effects);
                            assertNull(RegionScheduler.workerFailureOrNull());
                        } finally {
                            f.levels.put(f.level, f.runtime);
                            set(RegionScheduler.class, null, "active", true);
                            set(RegionScheduler.class, null, "pool", pool);
                        }
                        f.drainPlayerWork();
                        assertEquals(List.of("L", "remove", "command"), effects, "nothing ran twice");
                    } finally {
                        IslandEntityTracking.unregisterPlayerTracker(tracker);
                    }
                }));
            } finally {
                channel.finishAndReleaseAll();
            }
        } finally {
            AsyncIslandPlayerTicks.classifyAsRealPlayerForTest(null);
        }
    }

    /**
     * Review p5sc finding 1: while an entity ordinal holds the FIFO (here simulated as active on the
     * Main ingress), the stop settling moves no command behind the late half; the late half stays
     * open for the caller to report. The turn is otherwise eligible (back on Main, no handler
     * running), so only the held FIFO refuses the move. The field is restored before the stop.
     */
    private static void assertNoCommandMoveWhileAnEntityOrdinalHoldsTheFifo(
            AsyncIslandPlayerTicks.PlayerState state, ServerGamePacketListenerImpl listener) throws Exception {
        var move = AsyncIslandPlayerTicks.class.getDeclaredMethod("moveCommandsBehindLateHalfAtStopLocked",
                AsyncIslandPlayerTicks.PlayerState.class, ServerGamePacketListenerImpl.class,
                AsyncIslandPlayerTicks.PendingLate.class);
        move.setAccessible(true);
        synchronized (state) {
            assertEquals(IslandPlayerTurnSession.Phase.MAIN, state.session.view().phase());
            assertSame(listener, state.listenerGate);
            assertFalse(state.mainIngressHandlerActive);
            assertNull(state.activeMainEntityFallback);
            var before = new ArrayList<>(state.mainIngress);
            state.activeMainEntityFallback = before.get(before.size() - 1);
            try {
                assertEquals(false, move.invoke(null, state, listener, state.pendingRealLate),
                        "no command moves while an entity ordinal holds the FIFO");
            } finally {
                state.activeMainEntityFallback = null;
            }
            assertEquals(before, new ArrayList<>(state.mainIngress), "the FIFO keeps its order");
        }
    }

    /**
     * What {@code settleAtServerStop(MinecraftServer)} reads at the stop: the player list and the
     * server's open connections.
     */
    private static void exposeAtStop(MinecraftServer server, List<ServerPlayer> players,
                                     List<Connection> open) throws Exception {
        var playerList = unsafe().allocateInstance(net.minecraft.server.dedicated.DedicatedPlayerList.class);
        set(net.minecraft.server.players.PlayerList.class, playerList, "players", new ArrayList<>(players));
        set(MinecraftServer.class, server, "playerList", playerList);
        var connections = unsafe().allocateInstance(net.minecraft.server.network.ServerConnectionListener.class);
        set(net.minecraft.server.network.ServerConnectionListener.class, connections, "connections",
                java.util.Collections.synchronizedList(new ArrayList<>(open)));
        set(MinecraftServer.class, server, "connection", connections);
    }

    private static void unchecked(CheckedBody body) {
        try {
            body.run();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** No entity update for the player, from any tracker generation, and exactly one removal. */
    private static void assertNothingPublishedOneRemoval(Fixture f, List<String> effects) {
        assertFalse(effects.contains("publication") || effects.contains("successor publication"),
                "Main published the disconnecting player: " + effects);
        assertEquals(1, effects.stream().filter("remove"::equals).count(), "one removal: " + effects);
        assertEquals(IslandPlayerTurnSession.Phase.DISCONNECTED, f.player.state.session.view().phase());
    }

    /** Main's view of the late slot's hand-off: the owed listener tick's marker is queued. */
    private static void awaitTransferMarker(AsyncIslandPlayerTicks.PlayerState state,
                                            CompletableFuture<Void> late) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline && !late.isDone()) {
            synchronized (state) {
                var pending = state.pendingRealLate;
                if (pending != null && pending.mainListenerMarker != null) return;
            }
            Thread.onSpinWait();
        }
        synchronized (state) {
            var pending = state.pendingRealLate;
            assertTrue(pending != null && pending.mainListenerMarker != null,
                    "the late slot did not queue its transferred listener tick");
        }
    }

    /**
     * The race: the late slot hands the owed listener tick to
     * Main (its marker is queued, the state lock dropped) before anything shields the tracker of
     * the retained disconnect. Main's route in that window must not detach and publish the
     * disconnecting player. Main holds the tracker monitor across the window, so a step of
     * the late slot that needs that monitor waits until the route decided.
     */
    @Test
    void aMainRouteRacingTheLateTransferOfARetainedDisconnectPublishesNothing() throws Exception {
        AsyncIslandPlayerTicks.classifyAsRealPlayerForTest(TestPlayer.class);
        try (Fixture f = new Fixture()) {
            var channel = new EmbeddedChannel();
            try {
                f.withIngressMain(() -> withTestClock(() -> {
                    long t = 100L;
                    MainClock.publishForTest(t, 0L, 50_000_000L);
                    f.bindWire(channel);
                    TestListener listener = (TestListener) f.player.connection;
                    var effects = new ArrayList<String>();
                    TestPlayerTracker tracker = f.admittedTracker(effects);
                    listener.tickBody = () -> effects.add("L");
                    listener.disconnectBody = () -> removeAsChunkMapDoes(tracker, effects);
                    var state = f.player.state;
                    try {
                        var early = f.submitWorker(owner -> f.withCoordinatorClaim(owner, () -> {
                            f.publishEarly(t);
                            assertTrue(IslandCommands.routeFencedIslandBody(f.runtime, f.island,
                                    "tp off the island, then an onDisconnect with the channel open",
                                    () -> {
                                        cutBetweenHalves(f, BetweenHalvesCut.SOFT_OFF_ISLAND);
                                        f.player.connection.onDisconnect(
                                                new DisconnectionDetails(Component.literal("kicked")));
                                        return true;
                                    }));
                            IslandEntityTracking.flush(f.runtime, f.island);
                        }));
                        drainRoutedUntilDone(early);
                        IslandEntityTracking.Route route;
                        CompletableFuture<Void> late;
                        synchronized (tracker) {
                            late = f.submitWorker(owner -> f.withCoordinatorClaim(owner,
                                    () -> AsyncIslandPlayerTicks.runLate(f.island)));
                            awaitTransferMarker(state, late);
                            route = IslandEntityTracking.route(tracker, f.player);
                        }
                        assertEquals(IslandEntityTracking.Route.DROP, route,
                                "Main's route in the hand-off window published the disconnecting player");
                        late.get(5, TimeUnit.SECONDS);
                        f.drainPlayerWork();
                        assertEquals(List.of("L", "remove"), effects);
                        assertNothingPublishedOneRemoval(f, effects);
                    } finally {
                        IslandEntityTracking.unregisterPlayerTracker(tracker);
                    }
                }));
            } finally {
                channel.finishAndReleaseAll();
            }
        } finally {
            AsyncIslandPlayerTicks.classifyAsRealPlayerForTest(null);
        }
    }

    /**
     * The deterministic variant: Main's next tick reaches the
     * player's entity ordinal while the source island still owes the late half of a cut turn
     * ({@code markMainFallback} queues the transferred slot's marker in EARLY_DONE). A physical
     * disconnect retained after that, while the island still holds its late slot, must leave the
     * tracker to that island: Main's route between the routed body and the late slot publishes
     * nothing, and the late slot's transfer then finds its tracker where it left it.
     */
    @Test
    void aRetainedDisconnectAfterAMainFallbackQueuedTheTransferIsKeptByItsIsland() throws Exception {
        AsyncIslandPlayerTicks.classifyAsRealPlayerForTest(TestPlayer.class);
        try (Fixture f = new Fixture()) {
            var channel = new EmbeddedChannel();
            try {
                f.withIngressMain(() -> withTestClock(() -> {
                    long t = 100L;
                    MainClock.publishForTest(t, 0L, 50_000_000L);
                    Connection wire = f.bindWire(channel);
                    TestListener listener = (TestListener) f.player.connection;
                    var effects = new ArrayList<String>();
                    f.captureMainEntityBodies(effects);
                    TestPlayerTracker tracker = f.admittedTracker(effects);
                    listener.tickBody = () -> effects.add("L");
                    listener.disconnectBody = () -> removeAsChunkMapDoes(tracker, effects);
                    var state = f.player.state;
                    var unparked = new java.util.concurrent.CountDownLatch(1);
                    var mainChecked = new java.util.concurrent.CountDownLatch(1);
                    try {
                        var worker = f.submitWorker(owner -> f.withCoordinatorClaim(owner, () -> {
                            f.publishEarly(t);
                            assertTrue(IslandCommands.routeFencedIslandBody(f.runtime, f.island,
                                    "tp off the island, Main's next ordinal, then a socket close", () -> {
                                        cutBetweenHalves(f, BetweenHalvesCut.SOFT_OFF_ISLAND);
                                        MainClock.publishForTest(t + 1, 0L, 50_000_000L);
                                        assertTrue(AsyncIslandPlayerTicks.deferGlobalPassPlayerTick(f.player));
                                        synchronized (state) {
                                            assertNotNull(state.pendingRealLate.mainListenerMarker,
                                                    "markMainFallback queued the transferred slot in EARLY_DONE");
                                        }
                                        wire.disconnect(new DisconnectionDetails(Component.literal("kicked")));
                                        wire.handleDisconnection();
                                        synchronized (state) {
                                            assertNotNull(state.deferredPhysicalDisconnect,
                                                    "retained behind the island's entered late slot");
                                        }
                                        return true;
                                    }));
                            unparked.countDown();
                            assertTrue(mainChecked.await(5, TimeUnit.SECONDS));
                            IslandEntityTracking.flush(f.runtime, f.island);
                            AsyncIslandPlayerTicks.runLate(f.island);
                        }));
                        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                        while (unparked.getCount() > 0 && !worker.isDone()
                                && System.nanoTime() < deadline) {
                            if (IslandCommands.hasRoutedPending()) IslandCommands.drainRoutedBatch();
                            Thread.onSpinWait();
                        }
                        if (worker.isDone()) worker.get(5, TimeUnit.SECONDS);
                        IslandEntityTracking.Route route;
                        try {
                            route = mainRoute(f, tracker);
                        } finally {
                            mainChecked.countDown();
                        }
                        assertEquals(IslandEntityTracking.Route.DROP, route,
                                "Main published the disconnecting player while its island held the late slot");
                        worker.get(5, TimeUnit.SECONDS);
                        f.drainPlayerWork();
                        assertNothingPublishedOneRemoval(f, effects);
                    } finally {
                        mainChecked.countDown();
                        IslandEntityTracking.unregisterPlayerTracker(tracker);
                    }
                }));
            } finally {
                channel.finishAndReleaseAll();
            }
        } finally {
            AsyncIslandPlayerTicks.classifyAsRealPlayerForTest(null);
        }
    }

    /**
     * No mods needed: a cross-dimension teleport between the halves
     * retires the bound tracker and registers its successor in the new level; the late slot goes
     * to Main and closes into MAIN_HANDOFF; then the client's socket closes and Main's connection
     * loop retains the disconnect behind the queued listener tick (the {@code transferred}
     * branch). That retention must not fail stop on the successor, and Main must publish nothing
     * for the player until the disconnect body removed it, before and after the handoff closer.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aCrossDimensionCutThenASocketCloseInTheHandoffPublishesNothing(boolean closerFirst)
            throws Exception {
        AsyncIslandPlayerTicks.classifyAsRealPlayerForTest(TestPlayer.class);
        try (Fixture f = new Fixture()) {
            var channel = new EmbeddedChannel();
            try {
                f.withIngressMain(() -> withTestClock(() -> {
                    long t = 100L;
                    MainClock.publishForTest(t, 0L, 50_000_000L);
                    Connection wire = f.bindWire(channel);
                    TestListener listener = (TestListener) f.player.connection;
                    var effects = new ArrayList<String>();
                    TestPlayerTracker overworld = f.admittedTracker(effects);
                    TestPlayerTracker nether = new TestPlayerTracker(f.player, null);
                    nether.onSend = () -> effects.add("successor publication");
                    listener.tickBody = () -> effects.add("L");
                    listener.disconnectBody = () -> removeAsChunkMapDoes(nether, effects);
                    var state = f.player.state;
                    try {
                        f.onWorker(worker -> f.withCoordinatorClaim(worker, () -> {
                            f.publishEarly(t);
                            f.teleportToAnotherLevel(overworld, nether);
                        }));
                        f.onWorker(worker -> f.withCoordinatorClaim(worker,
                                () -> IslandEntityTracking.flush(f.runtime, f.island)));
                        f.onWorker(worker -> f.withCoordinatorClaim(worker,
                                () -> AsyncIslandPlayerTicks.runLate(f.island)));
                        assertEquals(IslandPlayerTurnSession.Phase.MAIN_HANDOFF,
                                state.session.view().phase());
                        if (closerFirst) runUntilTheCloserReachesMain(f);
                        wire.disconnect(new DisconnectionDetails(Component.literal("socket closed")));
                        wire.handleDisconnection();
                        synchronized (state) {
                            assertNotNull(state.deferredPhysicalDisconnect,
                                    "retained behind the transferred listener tick");
                        }
                        synchronized (nether) {
                            assertEquals(IslandEntityTracking.Route.DROP,
                                    IslandEntityTracking.route(nether, f.player));
                        }
                        f.drainPlayerWork();
                        assertEquals(List.of("L", "remove"), effects);
                        assertNothingPublishedOneRemoval(f, effects);
                        assertEquals(0, overworld.publications);
                        assertEquals(0, nether.publications);
                    } finally {
                        IslandEntityTracking.unregisterPlayerTracker(nether);
                        IslandEntityTracking.unregisterPlayerTracker(overworld);
                    }
                }));
            } finally {
                channel.finishAndReleaseAll();
            }
        } finally {
            AsyncIslandPlayerTicks.classifyAsRealPlayerForTest(null);
        }
    }

    /**
     * The cut between the halves: one routed body teleports the
     * player into another level and disconnects it (channel closed, or a mod's onDisconnect with
     * the channel open). The late transfer finds only the successor tracker; Main's route of that
     * successor must publish nothing until the disconnect body removed the player.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aCrossDimensionCutWithARetainedDisconnectLeavesTheSuccessorSilent(boolean channelStaysOpen)
            throws Exception {
        AsyncIslandPlayerTicks.classifyAsRealPlayerForTest(TestPlayer.class);
        try (Fixture f = new Fixture()) {
            var channel = new EmbeddedChannel();
            try {
                f.withIngressMain(() -> withTestClock(() -> {
                    long t = 100L;
                    MainClock.publishForTest(t, 0L, 50_000_000L);
                    Connection wire = f.bindWire(channel);
                    TestListener listener = (TestListener) f.player.connection;
                    var effects = new ArrayList<String>();
                    TestPlayerTracker overworld = f.admittedTracker(effects);
                    TestPlayerTracker nether = new TestPlayerTracker(f.player, null);
                    nether.onSend = () -> effects.add("successor publication");
                    listener.tickBody = () -> effects.add("L");
                    listener.disconnectBody = () -> removeAsChunkMapDoes(nether, effects);
                    try {
                        var worker = f.submitWorker(owner -> f.withCoordinatorClaim(owner, () -> {
                            f.publishEarly(t);
                            assertTrue(IslandCommands.routeFencedIslandBody(f.runtime, f.island,
                                    "execute in the_nether run tp, then a disconnect", () -> {
                                        unchecked(() -> f.teleportToAnotherLevel(overworld, nether));
                                        if (channelStaysOpen) {
                                            f.player.connection.onDisconnect(
                                                    new DisconnectionDetails(Component.literal("kicked")));
                                        } else {
                                            wire.disconnect(new DisconnectionDetails(Component.literal("kicked")));
                                            wire.handleDisconnection();
                                        }
                                        return true;
                                    }));
                            IslandEntityTracking.flush(f.runtime, f.island);
                            AsyncIslandPlayerTicks.runLate(f.island);
                        }));
                        drainRoutedUntilDone(worker);
                        synchronized (nether) {
                            assertEquals(IslandEntityTracking.Route.DROP,
                                    IslandEntityTracking.route(nether, f.player),
                                    "Main published the successor of a disconnecting player");
                        }
                        f.drainPlayerWork();
                        assertEquals(channelStaysOpen ? List.of("L", "remove") : List.of("remove"), effects);
                        assertNothingPublishedOneRemoval(f, effects);
                    } finally {
                        IslandEntityTracking.unregisterPlayerTracker(nether);
                        IslandEntityTracking.unregisterPlayerTracker(overworld);
                    }
                }));
            } finally {
                channel.finishAndReleaseAll();
            }
        } finally {
            AsyncIslandPlayerTicks.classifyAsRealPlayerForTest(null);
        }
    }

    /**
     * The rebuild: a round trip Overworld -> Nether -> back onto
     * the source level plus a retained disconnect, all between the halves. The successor of the
     * return leg sits in the source level, so a topology rebuild that leaves its chunk without an
     * island reroutes it. That reroute must neither fail stop on the pending disconnect nor
     * publish the player.
     */
    @Test
    void aRebuildReroutingTheSuccessorOfARetainedDisconnectPublishesNothing() throws Exception {
        AsyncIslandPlayerTicks.classifyAsRealPlayerForTest(TestPlayer.class);
        try (Fixture f = new Fixture()) {
            var channel = new EmbeddedChannel();
            try {
                f.withIngressMain(() -> withTestClock(() -> {
                    long t = 100L;
                    MainClock.publishForTest(t, 0L, 50_000_000L);
                    Connection wire = f.bindWire(channel);
                    TestListener listener = (TestListener) f.player.connection;
                    var effects = new ArrayList<String>();
                    TestPlayerTracker overworld = f.admittedTracker(effects);
                    TestPlayerTracker nether = new TestPlayerTracker(f.player, null);
                    TestPlayerTracker back = new TestPlayerTracker(f.player, null);
                    back.onSend = () -> effects.add("successor publication");
                    listener.tickBody = () -> effects.add("L");
                    listener.disconnectBody = () -> removeAsChunkMapDoes(back, effects);
                    try {
                        var worker = f.submitWorker(owner -> f.withCoordinatorClaim(owner, () -> {
                            f.publishEarly(t);
                            assertTrue(IslandCommands.routeFencedIslandBody(f.runtime, f.island,
                                    "a round trip through the Nether, then a socket close", () -> {
                                        unchecked(() -> f.teleportToAnotherLevel(overworld, nether));
                                        AsyncIslandPlayerTicks.invalidateForLifecycleMutation(f.player,
                                                RegionalPlayerEntityTicksV2.LifecycleMutationKind.HARD_EXIT);
                                        f.player.fabrolia$bumpPlayerLifecycleEpoch();
                                        f.player.localLevel = f.level;
                                        f.replaceTrackerInSameLevel(nether, back);
                                        synchronized (back) {
                                            back.fabrolia$setIslandTrackingOwner(f.island);
                                            f.island.pendingEntityUpdates.add(back);
                                        }
                                        wire.disconnect(new DisconnectionDetails(Component.literal("kicked")));
                                        wire.handleDisconnection();
                                        return true;
                                    }));
                            IslandEntityTracking.flush(f.runtime, f.island);
                            AsyncIslandPlayerTicks.runLate(f.island);
                        }));
                        drainRoutedUntilDone(worker);
                        rerouteIntoAGap(f, back);
                        assertEquals(IslandEntityTracking.Route.DROP, mainRoute(f, back));
                        f.drainPlayerWork();
                        assertEquals(List.of("remove"), effects);
                        assertNothingPublishedOneRemoval(f, effects);
                    } finally {
                        IslandEntityTracking.unregisterPlayerTracker(back);
                        IslandEntityTracking.unregisterPlayerTracker(nether);
                        IslandEntityTracking.unregisterPlayerTracker(overworld);
                    }
                }));
            } finally {
                channel.finishAndReleaseAll();
            }
        } finally {
            AsyncIslandPlayerTicks.classifyAsRealPlayerForTest(null);
        }
    }

    /**
     * The move inside the window: after the late transfer of a
     * retained disconnect, a routed body moves the player again before the disconnect body runs.
     * The old level's ChunkMap retires the tracker the shield was bound to and a level registers
     * a successor (another level: a cross-dimension teleport; the same level: the generation
     * change a respawn makes). The successor must stay silent too, and a rebuild that reroutes
     * it must not fail stop.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aTrackerGenerationChangeInsideTheRetainedWindowStaysSilent(boolean sameLevel)
            throws Exception {
        AsyncIslandPlayerTicks.classifyAsRealPlayerForTest(TestPlayer.class);
        try (Fixture f = new Fixture()) {
            var channel = new EmbeddedChannel();
            try {
                f.withIngressMain(() -> withTestClock(() -> {
                    Connection wire = f.bindWire(channel);
                    TestListener listener = (TestListener) f.player.connection;
                    var effects = new ArrayList<String>();
                    TestPlayerTracker tracker = f.admittedTracker(effects);
                    TestPlayerTracker successor = new TestPlayerTracker(f.player, null);
                    successor.onSend = () -> effects.add("successor publication");
                    TestPlayerTracker[] current = {tracker};
                    listener.tickBody = () -> effects.add("L");
                    listener.disconnectBody = () -> removeAsChunkMapDoes(current[0], effects);
                    try {
                        retainDisconnectAcrossALateTransfer(f, wire, BetweenHalvesCut.SOFT_OFF_ISLAND,
                                false, false);
                        if (sameLevel) f.replaceTrackerInSameLevel(tracker, successor);
                        else f.replaceTrackerInAnotherLevel(tracker, successor);
                        current[0] = successor;
                        synchronized (successor) {
                            assertEquals(IslandEntityTracking.Route.DROP,
                                    IslandEntityTracking.route(successor, f.player),
                                    "Main published the successor of a disconnecting player");
                        }
                        if (sameLevel) rerouteIntoAGap(f, successor);
                        f.drainPlayerWork();
                        assertEquals(List.of("remove"), effects);
                        assertNothingPublishedOneRemoval(f, effects);
                    } finally {
                        IslandEntityTracking.unregisterPlayerTracker(successor);
                        IslandEntityTracking.unregisterPlayerTracker(tracker);
                    }
                }));
            } finally {
                channel.finishAndReleaseAll();
            }
        } finally {
            AsyncIslandPlayerTicks.classifyAsRealPlayerForTest(null);
        }
    }

    /**
     * Membership staging for the self tracker of a retained
     * disconnect, with async islands on and off ({@code /fabrolia regions async off}). A
     * {@code false} answer lets the transformed updatePlayer/updatePlayers/removePlayer run
     * vanilla's own pairing at once: a viewer would get a spawn of the disconnecting player.
     * Each must keep the intent staged, as with async islands on, and schedule nothing.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void stagingForARetainedDisconnectPairsNobodyWithAsyncOnOrOff(boolean asyncOff)
            throws Exception {
        AsyncIslandPlayerTicks.classifyAsRealPlayerForTest(TestPlayer.class);
        try (Fixture f = new Fixture()) {
            var channel = new EmbeddedChannel();
            try {
                f.withIngressMain(() -> withTestClock(() -> {
                    Connection wire = f.bindWire(channel);
                    TestListener listener = (TestListener) f.player.connection;
                    var effects = new ArrayList<String>();
                    TestPlayerTracker tracker = f.admittedTracker(effects);
                    listener.tickBody = () -> effects.add("L");
                    listener.disconnectBody = () -> removeAsChunkMapDoes(tracker, effects);
                    TestPlayer viewer = f.newViewer();
                    try {
                        retainDisconnectAcrossALateTransfer(f, wire, BetweenHalvesCut.SOFT_OFF_ISLAND,
                                false, false);
                        f.runtime.asyncActive = !asyncOff;
                        tracker.acceptStaging = true;
                        try {
                            synchronized (tracker) {
                                assertTrue(IslandEntityTracking.stagePairingIfOwned(tracker, viewer),
                                        "updatePlayer would pair a viewer with the disconnecting player");
                                assertTrue(IslandEntityTracking.stageBulkPairingRefreshIfOwned(tracker),
                                        "updatePlayers would pair viewers with the disconnecting player");
                                assertTrue(IslandEntityTracking.stageRemovalIfOwned(tracker, viewer),
                                        "removePlayer would run outside the staged membership");
                                assertEquals(IslandEntityTracking.Route.DROP,
                                        IslandEntityTracking.route(tracker, f.player));
                            }
                        } finally {
                            f.runtime.asyncActive = true;
                        }
                        assertEquals(List.of("pair", "bulk", "remove"), tracker.staged);
                        f.drainPlayerWork();
                        assertEquals(List.of("remove"), effects);
                        assertNothingPublishedOneRemoval(f, effects);
                        assertEquals(0, tracker.pairingCommits, "no staged membership committed");
                    } finally {
                        IslandEntityTracking.unregisterPlayerTracker(tracker);
                    }
                }));
            } finally {
                channel.finishAndReleaseAll();
            }
        } finally {
            AsyncIslandPlayerTicks.classifyAsRealPlayerForTest(null);
        }
    }

    /**
     * Pre-5 review finding 2 (known deviation, counted): a round trip Overworld -> Nether -> back
     * onto the source island between the halves. Both legs are hard exits; the successor of the
     * return leg lands in the source island's chunks while that island still owns the session,
     * so the routing that stages its viewer pairings defers it to that island
     * ({@code shouldDeferTrackingPublication}). The snapshot releases it with the turn's Main
     * transfer and counts it as a released successor on the source island; the flush skips it,
     * so its first publication waits for Main's ownership of the player.
     */
    @Test
    void aRoundTripBackOntoTheSourceIslandReleasesAndCountsItsSuccessor() throws Exception {
        try (Fixture f = new Fixture()) {
            var channel = new EmbeddedChannel();
            try {
                f.withIngressMain(() -> withTestClock(() -> {
                    long source = 100L;
                    MainClock.publishForTest(source, 0L, 50_000_000L);
                    f.bindWire(channel);
                    var effects = new ArrayList<String>();
                    ((TestListener) f.player.connection).tickBody = () -> effects.add("source L");
                    TestPlayerTracker overworld = f.admittedTracker(effects);
                    TestPlayerTracker nether = new TestPlayerTracker(f.player, null);
                    TestPlayerTracker back = new TestPlayerTracker(f.player, null);
                    back.onSend = () -> effects.add("successor publication");
                    long releases = AsyncIslandPlayerTicks.LATE_TRACKING_RELEASES.sum();
                    long successors = AsyncIslandPlayerTicks.LATE_RELEASED_SUCCESSORS_ON_SOURCE.sum();
                    try {
                        f.onWorker(worker -> f.withCoordinatorClaim(worker, () -> {
                            f.publishEarly(source);
                            f.teleportToAnotherLevel(overworld, nether);
                            // The return leg: another hard exit, the Nether generation retired, the
                            // player back in the source level, its successor registered there.
                            AsyncIslandPlayerTicks.invalidateForLifecycleMutation(f.player,
                                    RegionalPlayerEntityTicksV2.LifecycleMutationKind.HARD_EXIT);
                            f.player.fabrolia$bumpPlayerLifecycleEpoch();
                            f.player.localLevel = f.level;
                            f.replaceTrackerInSameLevel(nether, back);
                            assertTrue(AsyncIslandPlayerTicks.shouldDeferTrackingPublication(f.player, f.island),
                                    "the source island still owns the session, so routing defers the successor");
                            synchronized (back) {
                                back.fabrolia$setIslandTrackingOwner(f.island);
                                f.island.pendingEntityUpdates.add(back);
                            }
                        }));
                        f.onWorker(worker -> f.withCoordinatorClaim(worker,
                                () -> IslandEntityTracking.flush(f.runtime, f.island)));
                        assertEquals(releases + 1, AsyncIslandPlayerTicks.LATE_TRACKING_RELEASES.sum());
                        assertEquals(successors + 1, AsyncIslandPlayerTicks.LATE_RELEASED_SUCCESSORS_ON_SOURCE.sum(),
                                "the release of a successor attached to the source island is counted");
                        assertSame(f.island, back.fabrolia$islandTrackingOwner(),
                                "the flush skipped the successor; it stays on the source island's cadence");
                        f.onWorker(worker -> f.withCoordinatorClaim(worker,
                                () -> AsyncIslandPlayerTicks.runLate(f.island)));
                        f.drainPlayerWork();
                        assertEquals(1, effects.stream().filter("source L"::equals).count(),
                                "the owed listener tick ran exactly once, on Main");
                        assertEquals(0, overworld.publications);
                        assertEquals(0, nether.publications);
                    } finally {
                        IslandEntityTracking.unregisterPlayerTracker(back);
                        IslandEntityTracking.unregisterPlayerTracker(nether);
                        IslandEntityTracking.unregisterPlayerTracker(overworld);
                    }
                }));
            } finally {
                channel.finishAndReleaseAll();
            }
        }
    }

    /**
     * A test that drove a fail-stop leaves W selected in its fixture pool, so the pool stops
     * through its failed-generation cleanup and rethrows that W. Accept exactly that failure.
     */
    private static void closeAfterSelectedFailStop(Fixture f, Throwable selected) throws Exception {
        try {
            f.close();
        } catch (Throwable thrown) {
            boolean same = false;
            for (Throwable cause = thrown; cause != null && !same; cause = cause.getCause()) {
                same = cause == selected;
            }
            if (selected == null || !same) throw thrown;
        }
    }

    /** Source pin: the late slot and the tracking snapshot take one shared route decision. */
    @Test
    void theTrackingSnapshotAndTheLateSlotShareOneRouteDecision() throws Exception {
        String a5 = java.nio.file.Files.readString(java.nio.file.Path.of(
                "src/main/java/com/axalotl/fabrolia/common/regions/AsyncIslandPlayerTicks.java"));
        String tracking = java.nio.file.Files.readString(java.nio.file.Path.of(
                "src/main/java/com/axalotl/fabrolia/common/regions/IslandEntityTracking.java"));
        int late = a5.indexOf("private static boolean runOneLateBody(IslandRegistry.PIsland island)");
        int route = a5.indexOf("LateSlotRoute route = lateSlotRouteLocked(pending, island);", late);
        int released = a5.indexOf("if (trackingReleased && !mainLateTransfer) {", route);
        int listener = a5.indexOf("runUnderConnectionLoop(pending.listener, pending.listener::tick);", released);
        assertTrue(late > 0 && route > late && released > route && listener > released,
                "the late slot decides through the shared route and enforces a release first");
        int release = a5.indexOf("static boolean releaseTrackingToMainLateLocked(");
        int routeOfRelease = a5.indexOf("LateSlotRoute route = lateSlotRouteLocked(pending, island);", release);
        assertTrue(routeOfRelease > release && a5.indexOf("if (!route.mainLateTransfer()) return false;",
                routeOfRelease) > routeOfRelease, "a release is granted only for the slot's own Main transfer");
        int snapshot = tracking.indexOf("snapshotPendingRealPlayerTrackers(\n");
        int legs = tracking.indexOf("|| !island.pendingEntityUpdates.contains(tracker))", snapshot);
        int ask = tracking.indexOf("&& !AsyncIslandPlayerTicks.releaseTrackingToMainLateLocked(", legs);
        int fail = tracking.indexOf("\"real-player late publication lost its admitted cadence: \"", ask);
        assertTrue(snapshot > 0 && legs > snapshot && ask > legs && fail > ask,
                "the snapshot asks for a release only after the cadence legs failed, else fails stop");
        assertEquals(2, TestSources.overlappingOccurrences(a5, "lateSlotRouteLocked(pending, island)"),
                "exactly the late slot and the release call the route");
    }

    private static Throwable rootCause(Throwable failure) {
        Throwable cause = failure;
        while (cause.getCause() != null && cause.getCause() != cause) cause = cause.getCause();
        return cause;
    }

    private static void withTestClock(CheckedBody body) throws Exception {
        Object previous = get(MainClock.class, null, "published");
        try {
            body.run();
        } finally {
            set(MainClock.class, null, "published", previous);
        }
    }

    /** The fixture's player counts as a real player for the lifecycle leases. */
    private static void withRealTestPlayer(Fixture f, CheckedBody body) throws Exception {
        set(Entity.class, f.player, "uuid", new java.util.UUID(0L, 100L));
        AsyncIslandPlayerTicks.classifyAsRealPlayerForTest(TestPlayer.class);
        try {
            body.run();
        } finally {
            AsyncIslandPlayerTicks.classifyAsRealPlayerForTest(null);
        }
    }

    private static Object invokePlayerTicks(String name, Class<?>[] signature, Object... args) throws Exception {
        var method = AsyncIslandPlayerTicks.class.getDeclaredMethod(name, signature);
        method.setAccessible(true);
        return method.invoke(null, args);
    }

    @Test
    void replacedListenerAndRetiredIslandCannotLendOwnership() throws Exception {
        try (Fixture f = new Fixture()) {
            f.onWorker(worker -> f.withClaim(worker, () -> {
                assertTrue(f.owns());
                ServerGamePacketListenerImpl original = f.player.connection;
                f.player.connection = (ServerGamePacketListenerImpl) unsafe().allocateInstance(ServerGamePacketListenerImpl.class);
                assertFalse(f.owns(), "the owner receipt names the exact listener lifetime");
                f.player.connection = original;
                f.island.retired = true;
                assertFalse(f.owns(), "retirement revokes a cached island receipt");
            }));
        }
    }

    @Test
    void hardExitAuthorityNeverSpreadsAcrossRideComponentNeighbors() {
        var hard = RegionalPlayerEntityTicksV2.LifecycleMutationKind.HARD_EXIT;
        var soft = RegionalPlayerEntityTicksV2.LifecycleMutationKind.SOFT_HANDOFF;
        var death = RegionalPlayerEntityTicksV2.LifecycleMutationKind.DEATH;
        assertEquals(hard, AsyncIslandPlayerLifecycle.effectivePlayerMutationKind(hard, true));
        assertEquals(soft, AsyncIslandPlayerLifecycle.effectivePlayerMutationKind(hard, false));
        assertEquals(death, AsyncIslandPlayerLifecycle.effectivePlayerMutationKind(death, true));
        assertEquals(soft, AsyncIslandPlayerLifecycle.effectivePlayerMutationKind(death, false));
    }

    @FunctionalInterface
    private interface CheckedBody { void run() throws Exception; }

    @FunctionalInterface
    private interface WorkerBody { void run(RegionWorkerThread worker) throws Exception; }

    @Test
    void mountedCameraPublicationClosesNestedAdmissionWithoutTeleportingItsOldRideComponent() throws Exception {
        try (Fixture f = new Fixture()) {
            Entity target = guardedItem();
            Entity vehicle = guardedItem();
            Entity copassenger = guardedItem();
            long identity = 1L;
            for (Entity entity : java.util.List.of(target, vehicle, copassenger, f.player)) {
                set(Entity.class, entity, "level", f.level);
                set(Entity.class, entity, "uuid", new java.util.UUID(0L, identity++));
                set(Entity.class, entity, "passengers", com.google.common.collect.ImmutableList.of());
            }
            set(Entity.class, vehicle, "passengers", com.google.common.collect.ImmutableList.of(f.player, copassenger));
            set(Entity.class, f.player, "vehicle", vehicle);
            set(Entity.class, copassenger, "vehicle", vehicle);
            f.player.cameraTarget = target;
            try {
                f.onWorker(worker -> f.withClaim(worker, () -> {
                    NetherPortalPlayerAccess.publishCamera(f.player);
                    f.player.rejectRideRead = true;
                    Object request = new Object();
                    var reservation = NetherPortalPlayerAccess.reserve(target, request);
                    assertNotNull(reservation);
                    try {
                        assertEquals(identitySet(java.util.List.of(target, f.player, vehicle, copassenger)),
                                identitySet(reservation.sourceReferences()));
                        assertTrue(reservation.isTeleportCandidate(f.player));
                        assertFalse(reservation.isTeleportCandidate(vehicle));
                        assertFalse(reservation.isTeleportCandidate(copassenger));
                        assertSame(request, NetherPortalPlayerAccess.requestForLifecycle(vehicle));
                        assertSame(request, NetherPortalPlayerAccess.requestForLifecycle(copassenger));
                    } finally {
                        reservation.cancel(null);
                        f.player.rejectRideRead = false;
                    }
                    assertNull(NetherPortalPlayerAccess.requestForLifecycle(vehicle));
                    NetherPortalPlayerAccess.withRidePublication(new Entity[]{vehicle}, () -> {
                        try {
                            set(Entity.class, f.player, "vehicle", null);
                            set(Entity.class, vehicle, "passengers", com.google.common.collect.ImmutableList.of(copassenger));
                        } catch (Exception problem) {
                            throw new AssertionError(problem);
                        }
                        NetherPortalPlayerAccess.withRidePublication(new Entity[]{f.player}, () -> {
                            NetherPortalPlayerAccess.publishCamera(f.player);
                            return null;
                        });
                        assertNull(NetherPortalPlayerAccess.reserve(target, new Object()),
                                "nested dismount publication cannot reopen the outer vehicle mutation");
                        return null;
                    });
                    var detached = NetherPortalPlayerAccess.reserve(target, new Object());
                    assertNotNull(detached);
                    try {
                        assertEquals(identitySet(java.util.List.of(target, f.player)), identitySet(detached.sourceReferences()),
                                "outer publication must retain the detached follower, not its former vehicle");
                    } finally {
                        detached.cancel(null);
                    }
                }));
            } finally {
                NetherPortalPlayerAccess.forgetCamera(f.player);
            }
        }
    }

    @Test
    void mainTrackingViewExcludesTheRetainedSourceSessionAfterAnOwnerlessCrossing() throws Exception {
        try (Fixture f = new Fixture()) {
            f.position(128, 0, f.source.gridKey);
            assertNull(f.runtime.islandOwnerOfChunk(f.player.chunkPosition().pack()));
            var early = f.player.state.session.tryReserveEarly(f.owner, 901L).orElseThrow();
            assertTrue(f.player.state.session.enterIslandBody(early));
            assertFalse(AsyncIslandPlayerTicks.tryRunMainTrackingView(f.player,
                    () -> fail("the source's entered movement still owns this player")));
            assertTrue(f.player.state.session.completeRealEarly(early));
            assertTrue(f.player.state.session.beginRealLate(early));
            assertTrue(f.player.state.session.completeRealLate(early));

            var admit = AsyncIslandPlayerTicks.class.getDeclaredMethod("ensureOwner",
                    AsyncIslandPlayerTicks.PlayerState.class, ServerPlayer.class,
                    ServerGamePacketListenerImpl.class, RegionizedServer.class,
                    IslandRegistry.PIsland.class, EpochDomain.class,
                    IslandPlayerTurnSession.PlayerKind.class);
            admit.setAccessible(true);
            synchronized (f.player.state) {
                assertSame(f.owner, admit.invoke(null, f.player.state, f.player, f.player.connection,
                        f.runtime, f.island, f.island.domain, IslandPlayerTurnSession.PlayerKind.REAL),
                        "the fixture must admit the idle source before the view acquires its lease");
            }
            assertTrue(AsyncIslandPlayerTicks.tryRunMainTrackingView(f.player, () -> {
                assertTrue(IslandCommands.mainHolds(f.island),
                        "source session identity, not current ownerless coordinates, grants exclusion");
                synchronized (f.player.state) {
                    try {
                        assertNull(admit.invoke(null, f.player.state, f.player, f.player.connection,
                                f.runtime, f.island, f.island.domain, IslandPlayerTurnSession.PlayerKind.REAL),
                                "a new island turn cannot attach during the complete view transaction");
                    } catch (ReflectiveOperationException failure) {
                        throw new AssertionError(failure);
                    }
                }
            }));
            synchronized (f.player.state) {
                assertSame(f.owner, admit.invoke(null, f.player.state, f.player, f.player.connection,
                        f.runtime, f.island, f.island.domain, IslandPlayerTurnSession.PlayerKind.REAL),
                        "the optional view must release session admission after its body");
            }
            assertFalse(f.island.unitClaim.get());
            assertFalse(IslandCommands.mainHolds(f.island));
        }
    }

    /** A turn takes the island's claim first and then looks whether Main uses the player. */
    @Test
    void aTurnOfTheIslandNeverMeetsTheLeaseOfMainsTrackingView() throws Exception {
        try (Fixture f = new Fixture()) {
            var stop = new java.util.concurrent.atomic.AtomicBoolean();
            var turns = new AtomicInteger();
            var met = new AtomicInteger();
            Thread unit = new Thread(() -> {
                while (!stop.get()) {
                    if (!f.island.unitClaim.compareAndSet(false, true)) continue;
                    for (int look = 0; look < 50; look++) {
                        synchronized (f.player.state) {
                            if (f.player.state.mainExecutionLeases != 0) met.incrementAndGet();
                        }
                    }
                    turns.incrementAndGet();
                    f.island.unitClaim.set(false);
                    Thread.onSpinWait();
                }
            }, "unit");
            unit.setDaemon(true);
            unit.start();
            int views = 0;
            for (long end = System.nanoTime() + 1_000_000_000L; System.nanoTime() < end; ) {
                if (AsyncIslandPlayerTicks.tryRunMainTrackingView(f.player, () -> {})) views++;
            }
            stop.set(true);
            unit.join(10_000L);
            assertTrue(views > 0 && turns.get() > 0, views + " views, " + turns + " turns");
            assertEquals(0, met.get(), "such a turn leaves the player's tick to Main");
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void afterASplitMainsTrackingViewWaitsForTheSessionToFollowThePlayer() throws Exception {
        try (Fixture f = new Fixture()) {
            long far = f.runtime.regionizer().grid.keyFor(80, 0);
            f.runtime.islandRegistry.applyRebuildCells(List.of(
                    new it.unimi.dsi.fastutil.longs.LongArrayList(f.island.cells),
                    it.unimi.dsi.fastutil.longs.LongArrayList.of(far)), 0L);
            ((Map<Long, EpochDomain>) get(RegionizedServer.class, f.runtime, "cellDomainSnapshot"))
                    .put(far, f.runtime.islandRegistry.byCell(far).domain);
            f.position(80, 0, far);
            var other = f.runtime.islandOwnerOfChunk(f.player.chunkPosition().pack());
            assertTrue(other != null && other != f.island && !f.island.retired);
            assertSame(f.owner, f.player.state.session.view().owner());
            assertFalse(AsyncIslandPlayerTicks.tryRunMainTrackingView(f.player,
                    () -> fail("the other island can start the player's turn at any moment")));
            f.position(8, 0, f.neighbor.gridKey);
            assertTrue(AsyncIslandPlayerTicks.tryRunMainTrackingView(f.player, () -> {}));
        }
    }

    @Test
    void netherPortalStatusRunsChunkTrackingUpdateDirectlyWhileReservationIsActive() throws Exception {
        try (Fixture f = new Fixture()) {
            var reservation = NetherPortalPlayerAccess.reserve(f.player, new Object());
            assertNotNull(reservation);
            try {
                assertNotNull(f.player.state.netherReservation);
                var mixinNode = com.axalotl.fabrolia.common.testsupport.TestAsm.readClass(
                        "com/axalotl/fabrolia/common/mixin/server/ChunkMapMixin");
                String wrapName = mixinNode.methods.stream()
                        .filter(m -> {
                            var anns = com.axalotl.fabrolia.common.testsupport.TestAsm.annotationStrings(m);
                            return anns.contains("Lcom/llamalad7/mixinextras/injector/wrapmethod/WrapMethod;")
                                    && anns.contains("updateChunkTracking");
                        })
                        .map(m -> m.name)
                        .findFirst().orElseThrow(() -> new AssertionError("missing @WrapMethod on updateChunkTracking"));
                var wrap = com.axalotl.fabrolia.common.mixin.server.ChunkMapMixin.class.getDeclaredMethod(
                        wrapName, ServerPlayer.class, com.llamalad7.mixinextras.injector.wrapoperation.Operation.class);
                wrap.setAccessible(true);
                var map = (com.axalotl.fabrolia.common.mixin.server.ChunkMapMixin) unsafe().allocateInstance(TestChunkMap.class);
                set(com.axalotl.fabrolia.common.mixin.server.ChunkMapMixin.class, map, "level", f.level);
                boolean[] ran = {false};
                boolean held = IslandCommands.mainClaimScoped(f.island);
                try {
                    wrap.invoke(map, f.player, (com.llamalad7.mixinextras.injector.wrapoperation.Operation<Void>) args -> {
                        assertTrue(Thread.holdsLock(map), "direct updateChunkTracking must hold ChunkMap monitor");
                        ran[0] = true;
                        return null;
                    });
                } finally {
                    if (held) IslandCommands.mainRelease(f.island);
                }
                assertTrue(ran[0], "updatePlayerStatus's updateChunkTracking must run even while netherReservation is active");
            } finally {
                reservation.cancel(null);
            }
        }
    }

    @Test
    void busyIslandUpdatesTrackingViewInItsOwnUnitWhenViewDistanceChanges() throws Exception {
        try (Fixture f = new Fixture()) {
            Object previousEnabled = get(RegionalPlayerEntityTicksV2.class, null, "enabled");
            set(RegionalPlayerEntityTicksV2.class, null, "enabled", true);
            set(Entity.class, f.player, "id", 1);
            var map = (TestChunkMap) unsafe().allocateInstance(TestChunkMap.class);
            var playerMap = new net.minecraft.server.level.PlayerMap();
            playerMap.addPlayer(f.player, false);
            set(com.axalotl.fabrolia.common.mixin.server.ChunkMapMixin.class, map, "level", f.level);
            set(com.axalotl.fabrolia.common.mixin.server.ChunkMapMixin.class, map, "playerMap", playerMap);
            map.viewDistance = 2;
            var bridge = (BridgeChunkMap) unsafe().allocateInstance(BridgeChunkMap.class);
            bridge.delegate = map;
            var source = (net.minecraft.server.level.ServerChunkCache)
                    unsafe().allocateInstance(net.minecraft.server.level.ServerChunkCache.class);
            set(net.minecraft.server.level.ServerChunkCache.class, source, "chunkMap", bridge);
            set(ServerLevel.class, f.level, "chunkSource", source);
            f.player.setChunkTrackingView(
                    net.minecraft.server.level.ChunkTrackingView.of(f.player.chunkPosition(), 2));
            f.island.playerStates.add(f.player.state);

            f.island.unitClaim.set(true);
            try {
                // While the unit runs, Main's periodic try is refused.
                assertFalse(AsyncIslandPlayerTicks.tryRunMainTrackingView(f.player,
                        () -> fail("Main must not enter while the unit holds the claim")));

                // Matching centre and distance skips without taking ChunkMap's monitor.
                var held = new java.util.concurrent.CountDownLatch(1);
                var release = new java.util.concurrent.CountDownLatch(1);
                Thread holder = new Thread(() -> {
                    synchronized (map) {
                        held.countDown();
                        try { release.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                    }
                }, "hold-chunkmap");
                holder.start();
                try {
                    assertTrue(held.await(5, TimeUnit.SECONDS));
                    AsyncIslandPlayerTicks.updateIslandChunkTracking(f.runtime, f.island);
                    assertEquals(0, map.updates);
                } finally {
                    release.countDown();
                    holder.join(5_000L);
                }

                map.viewDistance = 6;
                // Another island may already run the turn of a player who stands there.
                var home = f.player.chunkPosition();
                set(Entity.class, f.player, "chunkPosition", new ChunkPos(home.x() + 4096, home.z()));
                AsyncIslandPlayerTicks.updateIslandChunkTracking(f.runtime, f.island);
                assertEquals(0, map.updates);
                set(Entity.class, f.player, "chunkPosition", home);

                // Changed distance triggers updateChunkTracking under ChunkMap's monitor.
                AsyncIslandPlayerTicks.updateIslandChunkTracking(f.runtime, f.island);
                assertEquals(1, map.updates);
                assertTrue(map.heldMonitorOnUpdate);

                // Player outside PlayerMap is skipped.
                playerMap.removePlayer(f.player);
                AsyncIslandPlayerTicks.updateIslandChunkTracking(f.runtime, f.island);
                assertEquals(1, map.updates);

                // VMP chunk-watching flag skips even when view differs.
                playerMap.addPlayer(f.player, false);
                set(com.axalotl.fabrolia.common.mixin.server.ChunkMapMixin.class, map, "fabrolia$vmpChunkWatching", true);
                AsyncIslandPlayerTicks.updateIslandChunkTracking(f.runtime, f.island);
                assertEquals(1, map.updates);
            } finally {
                f.island.unitClaim.set(false);
                f.island.playerStates.remove(f.player.state);
                set(RegionalPlayerEntityTicksV2.class, null, "enabled", previousEnabled);
            }
        }
    }

    private static final class TestChunkMap extends com.axalotl.fabrolia.common.mixin.server.ChunkMapMixin {
        int viewDistance;
        int updates;
        boolean heldMonitorOnUpdate;
        private TestChunkMap() { super(null, null, null, false, null); }
        @Override protected boolean skipPlayer(ServerPlayer player) { return false; }
        @Override protected int getPlayerViewDistance(ServerPlayer player) { return viewDistance; }
        @Override protected void updateChunkTracking(ServerPlayer player) {
            updates++;
            heldMonitorOnUpdate = Thread.holdsLock(this);
        }
        @Override protected boolean playerIsCloseEnoughForSpawning(ServerPlayer player, ChunkPos pos) { return false; }
        @Override public List<ServerPlayer> getPlayers(ChunkPos pos, boolean borderOnly) { return List.of(); }
    }

    private static final class BridgeChunkMap extends net.minecraft.server.level.ChunkMap implements RegionTickingAccess {
        TestChunkMap delegate;
        private BridgeChunkMap() { super(null, null, null, null, null, null, null, null, null, null, 0, false); }
        @Override public Iterable<net.minecraft.server.level.ChunkHolder> fabrolia$visibleHolders() { return List.of(); }
        @Override public void fabrolia$flushDeferredOwnerUnloads() {}
        @Override public net.minecraft.server.level.ChunkHolder fabrolia$unloading(long chunkKey) { return null; }
        @Override public void fabrolia$forEachSpawnCountedPlayer(java.util.function.ObjLongConsumer<ServerPlayer> action) {}
        @Override public boolean fabrolia$playerCloseEnoughForSpawning(ServerPlayer player, ChunkPos pos) { return false; }
        @Override public void fabrolia$updateIslandChunkTracking(ServerPlayer player) {
            delegate.fabrolia$updateIslandChunkTracking(player);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void foreignCameraCustodyRejectsBusyPickupSoMainsLifecycleFenceCanFinish() throws Exception {
        try (Fixture f = new Fixture()) {
            Object previousEnabled = get(RegionalPlayerEntityTicksV2.class, null, "enabled");
            Object previousMain = get(ParallelProcessor.class, null, "server");
            Object previousFailure = get(RegionScheduler.class, null, "orphanFatalFailure");
            set(RegionalPlayerEntityTicksV2.class, null, "enabled", true);
            set(ParallelProcessor.class, null, "server", f.level.getServer());
            set(MinecraftServer.class, f.level.getServer(), "levels", Map.of());
            GuardedItem target = guardedItem();
            GuardedItem consumed = guardedItem();
            var handoff = f.player.state.session.beginMainHandoff(f.owner).orElseThrow();
            assertTrue(f.player.state.session.completeMainHandoff(handoff).orElseThrow().isEmpty());
            assertTrue(f.player.state.session.finishMainHandoff(handoff));
            int identity = 100;
            for (Entity entity : java.util.List.of(target, consumed, f.player)) {
                set(Entity.class, entity, "uuid", new java.util.UUID(0L, identity++));
                set(Entity.class, entity, "level", f.level);
                set(Entity.class, entity, "passengers", ImmutableList.of());
            }
            set(Entity.class, consumed, "passengers", ImmutableList.of(f.player));
            set(Entity.class, f.player, "vehicle", consumed);
            f.player.cameraTarget = target;
            Class<?> transferType = Class.forName(NetherPortalTransfers.class.getName() + "$Transfer");
            var constructor = transferType.getDeclaredConstructor(Entity.class, ServerLevel.class,
                    EpochDomain.class, long.class);
            constructor.setAccessible(true);
            Object transfer = constructor.newInstance(target, f.level, f.island.domain, 0L);
            java.util.concurrent.CountDownLatch custodyReady = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.atomic.AtomicBoolean lifecycleFinished = new java.util.concurrent.atomic.AtomicBoolean();
            FutureTask<Boolean> capture = new FutureTask<>(() -> {
                assertTrue(f.island.tryClaimAutonomousWork());
                f.island.noteClaim("foreign-camera-capture");
                try {
                    assertTrue((boolean) invokeTransfer(transfer, "captureTree", new Class<?>[]{Entity.class}, target));
                    NetherPortalPlayerAccess.publishCamera(f.player);
                    var reservation = NetherPortalPlayerAccess.reserve(target, transfer);
                    assertNotNull(reservation);
                    set(transferType, transfer, "players", reservation);
                    set(transferType, transfer, "capturing", true);
                    assertTrue(reservation.sourceReferences().stream().anyMatch(entity -> entity == consumed),
                            "camera follower custody must include the foreign ride's consumable");
                    custodyReady.countDown();
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (f.runtime.globalFenceIntentReceipt() == null && System.nanoTime() < deadline)
                        Thread.onSpinWait();
                    assertNotNull(f.runtime.globalFenceIntentReceipt(), "native lifecycle must actually request its Main fence");
                    boolean accepted = (boolean) invokeTransfer(transfer, "captureCustody", new Class<?>[0]);
                    assertFalse(consumed.pending);
                    assertFalse(((Map<?, ?>) get(NetherPortalTransfers.class, null, "SOURCES"))
                            .containsKey(consumed.getUUID()));
                    return accepted;
                } finally {
                    custodyReady.countDown();
                    invokeTransfer(transfer, "cancel", new Class<?>[]{Throwable.class}, (Object) null);
                    invokeTransfer(transfer, "finishCapture", new Class<?>[0]);
                    f.island.clearClaim();
                    f.island.unitClaim.set(false);
                }
            });
            Thread capturer = new RegionWorkerThread(capture, "foreign-camera-capture");
            Thread watchdog = Thread.ofPlatform().daemon().unstarted(() -> {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (!lifecycleFinished.get() && System.nanoTime() < deadline)
                    java.util.concurrent.locks.LockSupport.parkNanos(1_000_000L);
                if (!lifecycleFinished.get()) RegionScheduler.publishFatalAndSelectWinner(
                        new AssertionError("Main lifecycle fence and source custody retained each other's ownership"));
            });
            try {
                SyncItemPickup.wrap(null, consumed, () -> {
                    capturer.start();
                    try {
                        assertTrue(custodyReady.await(5, TimeUnit.SECONDS));
                        watchdog.start();
                        var scope = AsyncIslandPlayerLifecycle.begin(
                                RegionalPlayerEntityTicksV2.LifecycleMutationKind.SOFT_HANDOFF, consumed);
                        try {
                            assertTrue(IslandCommands.fenceWindowHeld(), "the actual lifecycle body must own Main's fence");
                            assertEquals(Boolean.FALSE, capture.get(5, TimeUnit.SECONDS),
                                    "custody must reject before Main releases the consumable");
                            assertFalse(consumed.pending);
                        } finally {
                            assertNull(scope.finish(null));
                        }
                    } catch (Exception failure) {
                        throw new AssertionError(failure);
                    } finally {
                        lifecycleFinished.set(true);
                    }
                });
                assertTrue(f.player.lifecycle > 0, "the native lifecycle scope must advance the player identity");
                assertEquals(IslandPlayerTurnSession.Phase.MAIN, f.player.state.session.view().phase());
            } finally {
                lifecycleFinished.set(true);
                capturer.join(5_000L);
                watchdog.join(5_000L);
                NetherPortalPlayerAccess.forgetCamera(f.player);
                set(RegionalPlayerEntityTicksV2.class, null, "enabled", previousEnabled);
                set(ParallelProcessor.class, null, "server", previousMain);
                set(RegionScheduler.class, null, "orphanFatalFailure", previousFailure);
            }
        }
    }

    private static Object invokeTransfer(Object transfer, String name, Class<?>[] parameters,
                                         Object... arguments) throws Exception {
        var method = transfer.getClass().getDeclaredMethod(name, parameters);
        method.setAccessible(true);
        return method.invoke(transfer, arguments);
    }

    private static GuardedItem guardedItem() throws Exception {
        GuardedItem item = (GuardedItem) unsafe().allocateInstance(GuardedItem.class);
        item.guard = new SyncItemPickup.Guard();
        return item;
    }

    private static final class GuardedItem extends net.minecraft.world.entity.item.ItemEntity
            implements SyncItemPickup.Guarded, ParallelProcessor.TickGuard {
        SyncItemPickup.Guard guard;
        volatile boolean pending;
        private GuardedItem() { super(null, null); }
        @Override public SyncItemPickup.Guard fabrolia$consumptionGuard() { return guard; }
        @Override public net.minecraft.world.phys.Vec3 position() { return net.minecraft.world.phys.Vec3.ZERO; }
        @Override public BlockPos blockPosition() { return BlockPos.ZERO; }
        @Override public net.minecraft.world.phys.Vec3 getDeltaMovement() { return net.minecraft.world.phys.Vec3.ZERO; }
        @Override public net.minecraft.world.entity.Pose getPose() { return net.minecraft.world.entity.Pose.STANDING; }
        @Override public boolean fabrolia$isPortalPending() { return pending; }
        @Override public void fabrolia$setPortalPending(boolean value) { pending = value; }
        @Override public EntityTickLease fabrolia$tickLease() { throw new AssertionError("not ticking"); }
        @Override public byte fabrolia$getSyncCache() { return 0; }
        @Override public void fabrolia$setSyncCache(byte value) {}
    }

    private static java.util.Set<Entity> identitySet(java.util.Collection<? extends Entity> entities) {
        java.util.Set<Entity> identities = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        identities.addAll(entities);
        return identities;
    }

    private static final class Fixture implements AutoCloseable {
        final RegionWorkerPool pool;
        final IslandRegistry.PIsland island;
        final TestLevel level;
        final RegionizedServer runtime;
        final TestPlayer player;
        final IslandPlayerTurnSession.OwnerStamp owner;
        final Region source;
        final Region neighbor;
        final Region distant;
        final Map<ServerLevel, RegionizedServer> levels;
        final ConcurrentLinkedQueue<TickTask> mainTasks = new ConcurrentLinkedQueue<>();
        final Object previousPool = get(RegionScheduler.class, null, "pool");
        final Object previousServer = get(RegionScheduler.class, null, "server");
        final Object previousActive = get(RegionScheduler.class, null, "active");
        final boolean previousThreading = FabroliaConfig.enableRegionThreading;

        @SuppressWarnings("unchecked")
        Fixture() throws Exception {
            assertNull(previousPool);
            MinecraftServer server = (MinecraftServer) unsafe().allocateInstance(com.axalotl.fabrolia.common.regions.TestDedicatedServer.class);
            set(MinecraftServer.class, server, "serverThread", Thread.currentThread());
            set(MinecraftServer.class, server, "levels", Map.of());
            set(net.minecraft.util.thread.BlockableEventLoop.class, server, "pendingRunnables", mainTasks);
            pool = new RegionWorkerPool(1);
            level = (TestLevel) unsafe().allocateInstance(TestLevel.class);
            level.server = server;
            runtime = new RegionizedServer(level, new RegionGrid(3));
            runtime.asyncActive = true;
            var cells = new it.unimi.dsi.fastutil.longs.LongArrayList();
            for (int chunk : new int[]{0, 8, 16}) {
                cells.add(runtime.regionizer().grid.keyFor(chunk, 0));
            }
            runtime.islandRegistry.applyRebuildCells(java.util.List.of(cells), 0L);
            island = runtime.islandRegistry.byCell(cells.getLong(0));
            island.level = level;
            island.domain.epoch = 8L;
            island.domain.entityDispatchCutEpoch = 7L;
            Long2ObjectOpenHashMap<EpochDomain> domains = new Long2ObjectOpenHashMap<>();
            for (int chunk : new int[]{0, 8, 16}) domains.put(runtime.regionizer().grid.keyFor(chunk, 0), island.domain);
            set(RegionizedServer.class, runtime, "cellDomainSnapshot", domains);
            source = runtime.regionizer().regionForGridKey(runtime.regionizer().grid.keyFor(0, 0));
            neighbor = runtime.regionizer().regionForGridKey(runtime.regionizer().grid.keyFor(8, 0));
            distant = runtime.regionizer().regionForGridKey(runtime.regionizer().grid.keyFor(16, 0));
            source.groupedEpoch = neighbor.groupedEpoch = distant.groupedEpoch = 8L;
            island.domain.entityDispatchCutEpoch = island.domain.dispatchedEpoch = 8L;
            player = (TestPlayer) unsafe().allocateInstance(TestPlayer.class);
            player.localLevel = level;
            // Vanilla's constructor invariant: Main player bodies walk the ride tree
            // (PlayerRemoteState.treeReachesOutsideIsland).
            set(Entity.class, player, "passengers", com.google.common.collect.ImmutableList.of());
            player.state = new AsyncIslandPlayerTicks.PlayerState();
            TestListener listener = (TestListener) unsafe().allocateInstance(TestListener.class);
            listener.state = player.state;
            player.connection = listener;
            player.connection.player = player;
            owner = new IslandPlayerTurnSession.OwnerStamp(player, player.connection, island,
                    island.id, island.gen, island.domain, 0L, 1L, IslandPlayerTurnSession.PlayerKind.REAL);
            assertTrue(player.state.session.attach(owner));
            position(8, 0, neighbor.gridKey);
            levels = (Map<ServerLevel, RegionizedServer>) get(RegionScheduler.class, null, "PER_LEVEL");
            pool.start();
            set(RegionScheduler.class, null, "pool", pool);
            set(RegionScheduler.class, null, "server", server);
            set(RegionScheduler.class, null, "active", true);
            FabroliaConfig.enableRegionThreading = true;
            levels.put(level, runtime);
        }

        void withIngressMain(CheckedBody body) throws Exception {
            Object priorMain = get(ParallelProcessor.class, null, "server");
            Object priorEnabled = get(RegionalPlayerEntityTicksV2.class, null, "enabled");
            try {
                set(ParallelProcessor.class, null, "server", level.getServer());
                set(RegionalPlayerEntityTicksV2.class, null, "enabled", true);
                body.run();
            } finally {
                set(RegionalPlayerEntityTicksV2.class, null, "enabled", priorEnabled);
                set(ParallelProcessor.class, null, "server", priorMain);
            }
        }

        List<InboundPacket> finishSessionOnMain(OwnerStamp current) {
            var session = player.state.session;
            var handoff = session.beginMainHandoff(current).orElseThrow();
            var fifo = session.completeMainHandoff(handoff).orElseThrow();
            assertTrue(session.finishMainHandoff(handoff));
            return fifo.stream().map(IslandPlayerTurnSession.PacketEnvelope::packet).toList();
        }

        void enqueueIngress(InboundPacket envelope) throws Exception {
            synchronized (player.state) {
                ingressOperation("enqueueMainIngressLocked", InboundPacket.class, envelope);
            }
        }

        void ingressOperation(String name, Class<?> argumentType, Object argument) throws Exception {
            var method = AsyncIslandPlayerTicks.class.getDeclaredMethod(name,
                    AsyncIslandPlayerTicks.PlayerState.class, ServerGamePacketListenerImpl.class, argumentType);
            method.setAccessible(true);
            method.invoke(null, player.state, player.connection, argument);
        }

        void position(int chunkX, int chunkZ, long indexedKey) throws Exception {
            set(Entity.class, player, "chunkPosition", new ChunkPos(chunkX, chunkZ));
            set(Entity.class, player, "blockPosition", new BlockPos(chunkX * 16, 64, chunkZ * 16));
            player.indexedKey = indexedKey;
        }

        boolean owns() { return AsyncIslandPlayerTicks.ownsLifecycleMutation(player); }

        void withClaim(RegionWorkerThread worker, CheckedBody body) throws Exception {
            worker.currentDomain = island.domain;
            assertTrue(island.tryClaimAutonomousWork());
            island.noteClaim("lifecycle-regression");
            worker.currentRegion = source;
            assertTrue(source.tryClaim(worker, source.domain, source.domain.epoch));
            try { body.run(); }
            finally {
                source.release(worker);
                source.finishClaimTransaction();
                island.clearClaim();
                island.unitClaim.set(false);
                worker.currentDomain = null;
            }
        }

        void onWorker(WorkerBody body) throws Exception {
            submitWorker(body).get(5L, TimeUnit.SECONDS);
        }

        CompletableFuture<Void> submitWorker(WorkerBody body) {
            CompletableFuture<Void> completion = new CompletableFuture<>();
            assertTrue(pool.enqueueGlobal(() -> {
                try {
                    body.run((RegionWorkerThread) Thread.currentThread());
                    completion.complete(null);
                } catch (Throwable failure) {
                    completion.completeExceptionally(failure);
                }
            }));
            return completion;
        }

        void withCoordinatorClaim(RegionWorkerThread worker, CheckedBody body) throws Exception {
            assertTrue(island.tryClaimAutonomousWork());
            island.noteClaim("player-lifecycle-regression");
            worker.currentDomain = island.domain;
            try {
                body.run();
            } finally {
                worker.currentDomain = null;
                island.clearClaim();
                island.unitClaim.set(false);
            }
        }

        IslandPlayerTurnSession.EarlyPermit<InboundPacket> publishEarly(long l) throws Exception {
            return publishEarly(l, null);
        }

        IslandPlayerTurnSession.EarlyPermit<InboundPacket> publishEarly(long l, CheckedBody afterEntry) throws Exception {
            island.domain.unitGameTime = l;
            var state = player.state;
            state.listenerGate = player.connection;
            var permit = state.session.tryReserveEarly(owner, island.domain.tickToken()).orElseThrow();
            assertTrue(state.session.enterIslandBody(permit));
            if (afterEntry != null) afterEntry.run();
            invokePlayerTicks("publishRealEarlySuccess",
                    new Class<?>[]{AsyncIslandPlayerTicks.PendingLate.class, IslandRegistry.PIsland.class},
                    new AsyncIslandPlayerTicks.PendingLate(state, player, player.connection, owner, permit), island);
            return permit;
        }

        /** The reserved packets of the player's turn on this worker; the name of what the turn does next. */
        @SuppressWarnings("unchecked")
        String replayPackets(IslandPlayerTurnSession.EarlyPermit<InboundPacket> permit) throws Exception {
            Class<?> type = Class.forName(AsyncIslandPlayerTicks.class.getName() + "$TurnContext");
            var constructor = type.getDeclaredConstructor(AsyncIslandPlayerTicks.PlayerState.class, ServerPlayer.class,
                    IslandRegistry.PIsland.class, OwnerStamp.class, IslandPlayerTurnSession.EarlyPermit.class, boolean.class);
            constructor.setAccessible(true);
            Object context = constructor.newInstance(player.state, player, island, owner, permit, false);
            var replay = AsyncIslandPlayerTicks.class.getDeclaredMethod("replayReservedPackets", type);
            replay.setAccessible(true);
            var turn = (ThreadLocal<Object>) get(AsyncIslandPlayerTicks.class, null, "TURN");
            turn.set(context);
            try {
                return replay.invoke(null, context).toString();
            } finally {
                turn.remove();
            }
        }

        void moveOffSource() throws Exception {
            AsyncIslandPlayerTicks.invalidateForLifecycleMutation(
                    player, RegionalPlayerEntityTicksV2.LifecycleMutationKind.SOFT_HANDOFF);
            player.fabrolia$bumpPlayerLifecycleEpoch();
            position(128, 0, source.gridKey);
        }

        /** A second connected player in the same level, a candidate viewer of the fixture player. */
        TestPlayer newViewer() throws Exception {
            TestPlayer viewer = (TestPlayer) unsafe().allocateInstance(TestPlayer.class);
            viewer.localLevel = level;
            set(Entity.class, viewer, "passengers", com.google.common.collect.ImmutableList.of());
            viewer.state = new AsyncIslandPlayerTicks.PlayerState();
            TestListener connection = (TestListener) unsafe().allocateInstance(TestListener.class);
            connection.state = viewer.state;
            viewer.connection = connection;
            connection.player = viewer;
            return viewer;
        }

        /** The source turn's self tracker as admission leaves it: registered, bound, in the cadence. */
        TestPlayerTracker admittedTracker(List<String> effects) {
            TestPlayerTracker tracker = new TestPlayerTracker(player, island);
            tracker.onSend = () -> effects.add("publication");
            IslandEntityTracking.registerPlayerTracker(tracker);
            synchronized (player.state) {
                player.state.trackingPublication.admit(tracker, null, owner, island);
            }
            island.pendingEntityUpdates.add(tracker);
            return tracker;
        }

        /**
         * The old level's ChunkMap drops the player (broadcastRemoved retires the bound
         * tracker generation), and the new level's TrackedEntity constructor registers its
         * successor. Unlike a real teleport this records no lifecycle cut by itself.
         */
        void replaceTrackerInAnotherLevel(TestPlayerTracker old, TestPlayerTracker successor)
                throws Exception {
            synchronized (old) {
                old.trackingState = IslandTrackedEntityAccess.TRACKING_RETIRED;
                IslandEntityTracking.retire(old);
            }
            TestLevel nether = (TestLevel) unsafe().allocateInstance(TestLevel.class);
            nether.server = level.getServer();
            nether.dimensionKey = Level.NETHER;
            player.localLevel = nether;
            IslandEntityTracking.registerPlayerTracker(successor);
        }

        /** The bound generation is retired and no level registers a successor (End credits). */
        void retireWithoutSuccessor(TestPlayerTracker old) {
            synchronized (old) {
                old.trackingState = IslandTrackedEntityAccess.TRACKING_RETIRED;
                IslandEntityTracking.retire(old);
            }
        }

        /** The bound generation is retired and the same level registers its successor. */
        void replaceTrackerInSameLevel(TestPlayerTracker old, TestPlayerTracker successor) {
            retireWithoutSuccessor(old);
            IslandEntityTracking.registerPlayerTracker(successor);
        }

        /**
         * ServerPlayer.teleport to another level, run by a Main body between the halves: the
         * teleport's hard lifecycle lease, the soft lease of its nested removeVehicle (the one
         * the between-halves log names), then the tracker generation change.
         */
        void teleportToAnotherLevel(TestPlayerTracker old, TestPlayerTracker successor)
                throws Exception {
            AsyncIslandPlayerTicks.invalidateForLifecycleMutation(
                    player, RegionalPlayerEntityTicksV2.LifecycleMutationKind.HARD_EXIT);
            player.fabrolia$bumpPlayerLifecycleEpoch();
            AsyncIslandPlayerTicks.invalidateForLifecycleMutation(
                    player, RegionalPlayerEntityTicksV2.LifecycleMutationKind.SOFT_HANDOFF);
            player.fabrolia$bumpPlayerLifecycleEpoch();
            replaceTrackerInAnotherLevel(old, successor);
        }

        Connection bindWire(EmbeddedChannel channel) throws Exception {
            Connection wire = new Connection(PacketFlow.SERVERBOUND);
            TestListener listener = (TestListener) player.connection;
            set(Connection.class, wire, "channel", channel);
            set(Connection.class, wire, "packetListener", listener);
            listener.testConnection = wire;
            listener.testServer = level.getServer();
            set(MinecraftServer.class, listener.testServer, "packetProcessor", new TestPacketProcessor());
            return wire;
        }

        void captureMainEntityBodies(List<String> effects) {
            player.lease = new EntityTickLease();
            level.tickProbe = entity -> {
                assertSame(player, entity);
                assertTrue(RegionalPlayerEntityTicksV2.isPhysicalServerThread(level.getServer()));
                effects.add("E");
            };
        }

        void drainPlayerWork() {
            for (int i = 0; i < 8; i++) {
                for (TickTask task; (task = mainTasks.poll()) != null;) task.run();
                // This is the entity-phase service point. Ownerless global E work
                // intentionally cannot run through the out-of-phase island drain.
                if (!RegionScheduler.drainReadyMainSyncTicks() && mainTasks.isEmpty()) return;
            }
            fail("the exact player work did not drain");
        }

        @Override public void close() throws Exception {
            try {
                withIngressMain(() -> {
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                    pool.stop(() -> {
                        for (TickTask task; (task = mainTasks.poll()) != null;) {
                            assertTrue(System.nanoTime() < deadline, "fixture Main tasks did not stop");
                            task.run();
                        }
                        assertTrue(System.nanoTime() < deadline, "fixture scheduler obligations did not stop");
                        pool.drainMainSafeAll(true);
                        RegionScheduler.drainMainSyncTicks();
                        IslandCommands.drainRoutedBatch();
                    });
                });
            } finally {
                levels.remove(level, runtime);
                FabroliaConfig.enableRegionThreading = previousThreading;
                set(RegionScheduler.class, null, "active", previousActive);
                set(RegionScheduler.class, null, "server", previousServer);
                set(RegionScheduler.class, null, "pool", previousPool);
            }
        }
    }

    private static final class TestLevel extends ServerLevel {
        MinecraftServer server;
        java.util.function.Consumer<Entity> tickProbe;
        ResourceKey<Level> dimensionKey = Level.OVERWORLD;
        net.minecraft.world.TickRateManager rate;
        private TestLevel() { super(null, null, null, null, null, null, null, false); }
        @Override public net.minecraft.world.TickRateManager tickRateManager() { return rate; }
        @Override public MinecraftServer getServer() { return server; }
        @Override public ResourceKey<Level> dimension() { return dimensionKey == null ? Level.OVERWORLD : dimensionKey; }
        @Override public void tickNonPassenger(Entity entity) { tickProbe.accept(entity); }
    }

    private static final class TestPlayer extends ServerPlayer
            implements AsyncIslandPlayerAccess, RegionKeyed, PlayerTickPhaseStamp, ParallelProcessor.TickGuard {
        AsyncIslandPlayerTicks.PlayerState state;
        ServerLevel localLevel;
        long indexedKey;
        Entity cameraTarget;
        boolean rejectRideRead;
        long lifecycle;
        volatile boolean pending;
        EntityTickLease lease;
        boolean dead;
        private TestPlayer() { super(null, null, null, null); }
        @Override public boolean isDeadOrDying() { return dead; }
        @Override public ServerLevel level() { return localLevel; }
        @Override public String getScoreboardName() { return "test player"; }
        @Override public Entity getCamera() { return cameraTarget == null ? this : cameraTarget; }
        @Override public Entity getVehicle() {
            if (rejectRideRead) throw new AssertionError("admission live-read a foreign follower's ride topology");
            return super.getVehicle();
        }
        @Override public boolean fabrolia$isPortalPending() { return pending; }
        @Override public void fabrolia$setPortalPending(boolean value) { pending = value; }
        @Override public EntityTickLease fabrolia$tickLease() {
            if (lease == null) throw new AssertionError("not ticking");
            return lease;
        }
        @Override public byte fabrolia$getSyncCache() { return 0; }
        @Override public void fabrolia$setSyncCache(byte value) {}
        @Override public AsyncIslandPlayerTicks.PlayerState fabrolia$asyncIslandPlayerState() { return state; }
        @Override public long fabrolia$playerLifecycleEpoch() { return lifecycle; }
        @Override public void fabrolia$bumpPlayerLifecycleEpoch() { lifecycle++; }
        @Override public long fabrolia$getRegionKey() { return indexedKey; }
        @Override public void fabrolia$setRegionKey(long key) { indexedKey = key; }
        @Override public boolean fabrolia$tryMarkRegionTick(long token) { throw new AssertionError("not an entity tick"); }
        @Override public boolean fabrolia$carryRegionTickMark(long from, long to) { throw new AssertionError("not a migration"); }
    }

    private static final class TestListener extends ServerGamePacketListenerImpl
            implements AsyncIslandListenerAccess, ServerCommonPacketListenerAccessor,
            ReconfigurationDeparture.ListenerTicks {
        AsyncIslandPlayerTicks.PlayerState state;
        MinecraftServer testServer;
        Connection testConnection;
        Runnable tickBody;
        Runnable disconnectBody;
        /** Records a handled keep-alive; null: vanilla's handler. */
        Runnable keepAliveBody;
        boolean awaitsTeleport;
        private TestListener() { super(null, null, null, null); }
        @Override public void handleKeepAlive(ServerboundKeepAlivePacket packet) {
            if (keepAliveBody == null) super.handleKeepAlive(packet);
            else keepAliveBody.run();
        }
        @Override public boolean fabrolia$awaitsTeleport() { return awaitsTeleport; }
        @Override public MinecraftServer fabrolia$getServer() { return testServer; }
        @Override public Connection fabrolia$getConnection() { return testConnection; }
        @Override public void tick() { tickBody.run(); }
        // The departure's duck (a mixin in production): no Nether tick is owed in these fixtures.
        @Override public int fabrolia$listenerTickCount() { return 0; }
        @Override public boolean fabrolia$listenerConnected() { return true; }
        @Override public void onDisconnect(DisconnectionDetails details) {
            AsyncIslandPlayerTicks.runPhysicalMainDisconnect(this, testServer, disconnectBody);
        }
        @Override public AsyncIslandPlayerTicks.PlayerState fabrolia$asyncIslandPlayerState() { return state; }
        @Override public boolean fabrolia$bindAsyncIslandPlayerState(AsyncIslandPlayerTicks.PlayerState candidate) {
            if (state != null) return state == candidate;
            state = candidate;
            return true;
        }
        @Override public boolean fabrolia$unbindAsyncIslandPlayerState(AsyncIslandPlayerTicks.PlayerState expected) {
            if (state != expected) return false;
            state = null;
            return true;
        }
    }

    private static final class TestPacketProcessor extends PacketProcessor implements PacketProcessorAccessor {
        /** stopServer closes vanilla's packet processor first. */
        volatile boolean closed;
        TestPacketProcessor() { super(Thread.currentThread()); }
        @Override public boolean fabrolia$isClosed() { return closed; }
    }
}
