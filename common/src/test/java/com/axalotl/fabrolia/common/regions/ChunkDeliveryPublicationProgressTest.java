package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.platform.MinecraftPlatform;
import com.axalotl.fabrolia.common.platform.PlatformUtils;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.DefaultEventLoop;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.SharedConstants;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.game.ClientboundChunkBatchFinishedPacket;
import net.minecraft.network.protocol.game.ClientboundChunkBatchStartPacket;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.field;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.invoke;

/**
 * Executes real selection, reservations, admission, receipt consumption, Main
 * completion and ACK. Unsafe substitutes an already-loaded world/READY snapshot
 * and the listener duck normally installed by Mixin; packet encoding and world
 * simulation are deliberately outside this fixture. No publication state is set.
 *
 * The first publication starts at sendNextChunks' post-selection scheduling
 * boundary: the real selectCandidate creates its nonempty reservation list, the
 * real constructor receives it, and only the Main-owned active slot is installed
 * reflectively. Splitting the unchanged publish phases lets the actual EventLoop
 * consume its receipt before Main resumes, without sleeps or a production hook.
 */
@Isolated
class ChunkDeliveryPublicationProgressTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @ParameterizedTest(name = "empty receipt consumed before Main tail: {0}")
    @ValueSource(booleans = {true, false})
    void emptyReceiptDoesNotStrandTheNextReadyChunk(boolean consumeBeforeMainTail)
            throws Exception {
        try (Fixture fixture = new Fixture()) {
            ChunkDelivery.Rec stale = fixture.ready();
            ChunkDelivery.Entry staleEntry = stale.entry;
            ArrayList<ChunkDelivery.Reservation> selected = new ArrayList<>();
            Method select = ChunkDelivery.class.getDeclaredMethod("selectCandidate",
                    ServerLevel.class, RegionizedServer.class, ChunkDelivery.PlayerState.class,
                    ChunkDelivery.Rec.class, ArrayList.class);
            select.setAccessible(true);
            invoke(select, null, fixture.level, null, fixture.state, stale, selected);
            assertEquals(1, selected.size(), "production must select a real READY reservation");

            Class<?> publicationType = Class.forName(ChunkDelivery.class.getName() + "$BatchPublication");
            Constructor<?> constructor = publicationType.getDeclaredConstructor(
                    ChunkDelivery.PlayerState.class, ServerPlayer.class, ChunkDelivery.Reservation[].class);
            constructor.setAccessible(true);
            Object publication = constructor.newInstance(fixture.state, fixture.player,
                    selected.toArray(ChunkDelivery.Reservation[]::new));
            field(ChunkDelivery.PlayerState.class, "activePublication").set(fixture.state, publication);

            // The snapshot was valid at selection. A real write begins during
            // the offer, so admitAfterBatchOffer must reject its sealed generation.
            fixture.listener.onOffer = fixture.chunk::fabrolia$bumpWriteGen;
            Method admit = publicationType.getDeclaredMethod("admitPublication", ServerPlayer.class);
            Method finish = publicationType.getDeclaredMethod("finishPublicationOnMain", Throwable.class);
            admit.setAccessible(true);
            finish.setAccessible(true);
            Throwable failure = (Throwable) invoke(admit, publication, fixture.player);
            assertNull(failure);
            assertEquals(1, fixture.state.retriesFence);
            assertEquals(0, staleEntry.refs.get(), "the stale snapshot is no longer retained");

            if (consumeBeforeMainTail) {
                fixture.listener.release.countDown();
                fixture.awaitReceipts();
            }
            invoke(finish, publication, failure);

            assertEquals(List.of(), fixture.listener.packets,
                    "an all-stale receipt must emit no Start, full packet or Finished");
            assertEquals(0, ChunkDelivery.applyCompletedChunkBatch(fixture.player));
            assertTrue(fixture.state.outstanding.isEmpty(), "empty work creates no ACK obligation");

            ChunkDelivery.Rec successor = fixture.ready();
            net.minecraft.network.protocol.Packet<?> expectedFull = successor.entry.packet;
            assertEquals(0, ChunkDelivery.sendNextChunks(fixture.player, fixture.level, 1));
            // In the delayed case, the old empty receipt is still queued while
            // this newer publication owns the sender slot. Its completion must
            // not detach the successor or manufacture an old ACK obligation.
            fixture.listener.release.countDown();
            fixture.awaitReceipts();
            assertEquals(3, fixture.listener.packets.size(),
                    "a consumed empty receipt must not permanently occupy the sender slot: "
                            + "the later READY chunk needs Start/full/Finished");
            assertSame(ClientboundChunkBatchStartPacket.INSTANCE, fixture.listener.packets.get(0));
            assertSame(expectedFull, fixture.listener.packets.get(1));
            ClientboundChunkBatchFinishedPacket finished = assertInstanceOf(
                    ClientboundChunkBatchFinishedPacket.class, fixture.listener.packets.get(2));
            assertEquals(1, finished.batchSize());
            assertEquals(1, ChunkDelivery.applyCompletedChunkBatch(fixture.player),
                    "only the real successful successor advances Main pacing");
            assertEquals(0, ChunkDelivery.applyCompletedChunkBatch(fixture.player),
                    "the successful completion is consumed exactly once");
            assertEquals(1, fixture.state.outstanding.size());
            ChunkDelivery.onAck(fixture.player);
            assertEquals(ChunkDelivery.St.ACKNOWLEDGED, successor.st,
                    "one ACK must acknowledge the successor, not an empty predecessor");
            assertTrue(fixture.state.outstanding.isEmpty());
            assertEquals(1, fixture.state.acked);
            assertEquals(0, fixture.state.staleAcks);
        }
    }

    @Test
    void pendingLookupFollowsAdmissionReplacementAndForgetReentry() throws Exception {
        try (Fixture fixture = new Fixture()) {
            long key = fixture.chunk.position.pack();
            assertFalse(ChunkDelivery.isPending(fixture.player, key));
            ChunkDelivery.Rec old = fixture.ready();
            assertTrue(ChunkDelivery.isPending(fixture.player, key));

            ChunkDelivery.sendNextChunks(fixture.player, fixture.level, 1);
            assertFalse(ChunkDelivery.isPending(fixture.player, key),
                    "admission opens the gate before the EventLoop sends the packet");
            fixture.listener.release.countDown();
            fixture.awaitReceipts();
            assertEquals(1, ChunkDelivery.applyCompletedChunkBatch(fixture.player));
            ChunkDelivery.onAck(fixture.player);
            assertEquals(ChunkDelivery.St.ACKNOWLEDGED, old.st);

            ChunkDelivery.track(fixture.player, fixture.chunk);
            assertTrue(ChunkDelivery.isPending(fixture.player, key),
                    "replacement is pending even at an already acknowledged key");

            List<Boolean> pendingDuringForgetOffer = new ArrayList<>();
            fixture.listener.onForgetOffer = () ->
                    pendingDuringForgetOffer.add(ChunkDelivery.isPending(fixture.player, key));
            assertTrue(ChunkDelivery.untrack(fixture.player, fixture.chunk.position),
                    "replacement inherits the old client's exposure");
            assertEquals(List.of(false), pendingDuringForgetOffer,
                    "reentrant lookup sees the retirement before Forget is offered");
            assertFalse(ChunkDelivery.isPending(fixture.player, key));
            fixture.awaitReceipts();
            assertEquals(4, fixture.listener.packets.size());
            assertEquals(new ClientboundForgetLevelChunkPacket(fixture.chunk.position),
                    fixture.listener.packets.getLast());

            ChunkDelivery.track(fixture.player, fixture.chunk);
            assertTrue(ChunkDelivery.isPending(fixture.player, key));
            ChunkDelivery.quit(fixture.player);
            assertFalse(ChunkDelivery.isPending(fixture.player, key));
        }
    }

    @Test
    void retirementAndRollbackCannotHideAnotherPendingChunk() throws Exception {
        try (Fixture fixture = new Fixture()) {
            var player = fixture.player;
            var first = fixture.ready();
            var reservation = first.tryReserve();
            TestChunk second = fixture.allocate(TestChunk.class);
            second.localLevel = fixture.level;
            second.position = new ChunkPos(-3, 4);
            ChunkDelivery.track(player, second);
            reservation.rollback();
            assertTrue(ChunkDelivery.isPending(player, first.chunkKey));

            ChunkDelivery.track(player, fixture.chunk);
            assertEquals(ChunkDelivery.St.REPLACED, first.st);
            ChunkDelivery.untrack(player, second.position);
            assertFalse(ChunkDelivery.isPending(player, second.position.pack()));
            assertTrue(ChunkDelivery.isPending(player, first.chunkKey),
                    "replacing the first record must leave its successor pending");
            ChunkDelivery.untrack(player, fixture.chunk.position);
            assertFalse(ChunkDelivery.isPending(player, first.chunkKey));
        }
    }

    @Test
    void aReturningListenerGetsItsOwnSessionBesideAnUnretiredOne() throws Exception {
        try (Fixture fixture = new Fixture()) {
            // Same UUID, new listener and player while the old session is not retired yet:
            // reconfiguration re-entry, or a duplicate-login / Carpet shadow replacement
            // that places the new player before the old onDisconnect runs.
            TestPlayer returning = fixture.returningPlayer(fixture.allocateListener());
            fixture.begin(returning);
            ChunkDelivery.track(returning, fixture.chunk);
            long key = fixture.chunk.position.pack();
            assertTrue(ChunkDelivery.isPending(returning, key), "the new listener must not starve");
            ChunkDelivery.PlayerState session = fixture.players().get(returning.connection);
            assertNotSame(fixture.state, session);
            assertSame(fixture.state, fixture.players().get(fixture.listener));

            ChunkDelivery.quit(fixture.player);
            assertTrue(fixture.state.closed);
            assertSame(session, fixture.players().get(returning.connection),
                    "the old listener's teardown retires only its own session");
            assertTrue(ChunkDelivery.isPending(returning, key));
            ChunkDelivery.quit(returning);
        }
    }

    @Test
    void reconfigurationRetiresTheSessionAndTheReturningListenerReceivesChunks() throws Exception {
        try (Fixture fixture = new Fixture()) {
            ChunkDelivery.Rec old = fixture.ready();
            fixture.listener.release.countDown();
            ChunkDelivery.sendNextChunks(fixture.player, fixture.level, 1);
            fixture.awaitReceipts();
            assertEquals(1, ChunkDelivery.applyCompletedChunkBatch(fixture.player));
            assertEquals(1, fixture.state.outstanding.size());

            // switchToConfig: removePlayerFromWorld detached the player, then the hook retires.
            field(ServerPlayer.class, "disconnected").setBoolean(fixture.player, true);
            var offMain = assertThrows(IllegalStateException.class,
                    () -> ChunkDelivery.leaveForConfiguration(fixture.player),
                    "retirement mutates Main-owned batch obligations");
            assertSame(offMain, field(RegionScheduler.class, "orphanFatalFailure").get(null),
                    "the off-Main retirement publishes its fatal before the rethrow");
            fixture.clearFatal();
            assertSame(fixture.state, fixture.players().get(fixture.listener), "a refused retirement changes nothing");
            assertFalse(fixture.state.closed);
            fixture.physicalMain(fixture.level);
            ChunkDelivery.leaveForConfiguration(fixture.player);
            assertTrue(fixture.state.closed);
            assertTrue(fixture.state.outstanding.isEmpty(), "the old listener's obligations die with it");
            assertTrue(old.isTerminal());
            assertNull(fixture.players().get(fixture.listener));
            ChunkDelivery.track(fixture.player, fixture.chunk);
            assertNull(fixture.players().get(fixture.listener),
                    "a late callback of the retired session must not recreate it");

            TestListener returningListener = fixture.allocateListener();
            TestPlayer returning = fixture.returningPlayer(returningListener);
            fixture.begin(returning);
            ChunkDelivery.PlayerState session = fixture.players().get(returningListener);
            assertNotNull(session);
            assertNotSame(fixture.state, session);
            ChunkDelivery.track(returning, fixture.chunk);
            long key = fixture.chunk.position.pack();
            assertTrue(ChunkDelivery.isPending(returning, key));

            ChunkDelivery.track(fixture.player, fixture.chunk);
            ChunkDelivery.quit(fixture.player);
            assertSame(session, fixture.players().get(returningListener),
                    "the retired listener's late teardown must not retire its successor");

            fixture.sealTracked(session, fixture.chunk);
            returningListener.release.countDown();
            ChunkDelivery.sendNextChunks(returning, fixture.level, 1);
            for (Future<?> receipt : returningListener.receipts) {
                receipt.get(5, TimeUnit.SECONDS);
            }
            assertEquals(3, returningListener.packets.size());
            assertSame(ClientboundChunkBatchStartPacket.INSTANCE, returningListener.packets.get(0));
            assertInstanceOf(ClientboundLevelChunkWithLightPacket.class, returningListener.packets.get(1));
            assertEquals(1, assertInstanceOf(ClientboundChunkBatchFinishedPacket.class,
                    returningListener.packets.get(2)).batchSize());
            ChunkDelivery.quit(returning);
        }
    }

    @Test
    void aReadyMarkThatWinsTheChunkClaimRetiresTheOwedLoaderEvent() throws Exception {
        try (Fixture f = new Fixture(); var ignored = loaderEvents()) {
            f.deliver();
            var playerIsland = new IslandRegistry.PIsland(1, 0);
            var chunkIsland = new IslandRegistry.PIsland(2, 0);
            var playerChunk = new ChunkPos(f.chunk.position.x() + 80, f.chunk.position.z());
            field(Entity.class, "chunkPosition").set(f.player, playerChunk);
            f.async(Map.of(playerChunk, playerIsland, f.chunk.position, chunkIsland));

            var probe = f.allocate(ClaimProbeServer.class);
            field(MinecraftServer.class, "serverThread").set(probe, Thread.currentThread());
            probe.atChunkClaim = () -> IslandCommands.mainHolds(playerIsland);
            probe.beforeClaim = () -> {
                var mark = new FutureTask<Void>(() -> {
                    assertTrue(chunkIsland.tryClaimAutonomousWork());
                    try {
                        // onChunkReadyToSend can mark a recipient on the chunk's thread.
                        ChunkDelivery.track(f.player, f.chunk);
                    } finally {
                        chunkIsland.unitClaim.set(false);
                    }
                    return null;
                });
                Thread.ofPlatform().daemon().start(mark);
                try {
                    mark.get(5, TimeUnit.SECONDS);
                } catch (Exception failure) {
                    throw new AssertionError(failure);
                }
            };
            field(RegionScheduler.class, "server").set(null, probe);

            var attachment = new ClientboundLevelChunkWithLightPacket(-1, -1, null, null);
            VanillaChunkSends.follow(f.player, f.level, sent -> f.listener.send(attachment));
            f.awaitReceipts();
            assertTrue(ChunkDelivery.isPending(f.player, f.chunk.position.pack()), "the ready mark replaced the record");
            assertEquals(List.of(), f.listener.packets.subList(3, f.listener.packets.size()),
                    "the old send must not deliver attachments after its tracking record was replaced");

            Packet<?> packet = f.sealTracked(f.chunk).entry.packet;
            ChunkDelivery.sendNextChunks(f.player, f.level, 1);
            VanillaChunkSends.follow(f.player, f.level, sent -> f.listener.send(attachment));
            f.awaitReceipts();
            assertEquals(List.of(ClientboundChunkBatchStartPacket.INSTANCE, packet,
                    new ClientboundChunkBatchFinishedPacket(1), attachment),
                    f.listener.packets.subList(3, f.listener.packets.size()));
        }
    }

    private static AutoCloseable loaderEvents() throws ReflectiveOperationException {
        Field platform = field(PlatformUtils.class, "minecraftPlatform");
        Object previous = platform.get(null);
        platform.set(null, new MinecraftPlatform() {
            @Override public boolean firesChunkSent() { return true; }
        });
        return () -> platform.set(null, previous);
    }

    @Test
    void concurrentFirstMarksOfAFreshLoginLandInTheSessionItsMembershipBegan() throws Exception {
        try (Fixture fixture = new Fixture()) {
            TestChunk second = fixture.chunkAt(-3, 4);
            var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
            try {
                for (int round = 0; round < 2_000; round++) {
                    // A fresh login: its membership creates the session on Main before any
                    // mark, then Main's ready callback and an island's move race as first marks.
                    TestPlayer login = fixture.returningPlayer(fixture.allocateListener());
                    ChunkDelivery.PlayerState session = fixture.begin(login);
                    assertNotNull(session);
                    var start = new java.util.concurrent.CyclicBarrier(2);
                    Future<?> main = executor.submit(() -> {
                        start.await();
                        ChunkDelivery.track(login, fixture.chunk);
                        return null;
                    });
                    Future<?> island = executor.submit(() -> {
                        start.await();
                        ChunkDelivery.track(login, second);
                        return null;
                    });
                    main.get(5, TimeUnit.SECONDS);
                    island.get(5, TimeUnit.SECONDS);
                    assertSame(session, fixture.players().get(login.connection), "round " + round);
                    assertTrue(ChunkDelivery.isPending(login, fixture.chunk.position.pack()),
                            "round " + round + ": the first mark was dropped");
                    assertTrue(ChunkDelivery.isPending(login, second.position.pack()),
                            "round " + round + ": the second mark was dropped");
                    ChunkDelivery.quit(login);
                }
            } finally {
                executor.shutdownNow();
            }
        }
    }

    @Test
    void aMarkBeforeMembershipOpensTheSessionOnMainAndFailsLoudOffMain() throws Exception {
        try (Fixture fixture = new Fixture()) {
            TestPlayer stranger = fixture.returningPlayer(fixture.allocateListener());
            // Off Main (the fixture level has no server thread here) a mark never creates a session.
            var failure = assertThrows(IllegalStateException.class,
                    () -> ChunkDelivery.track(stranger, fixture.chunk));
            assertTrue(failure.getMessage().contains("never began a session"), failure.getMessage());
            assertTrue(failure.getMessage().contains("off physical Main"), failure.getMessage());
            assertNotNull(field(RegionScheduler.class, "orphanFatalFailure").get(null), "the mark fail-stops");
            fixture.clearFatal();
            assertNull(fixture.players().get(stranger.connection), "an off-Main mark must not create a session");
            // Creation is a Main edge for the membership as well.
            assertThrows(IllegalStateException.class,
                    () -> ChunkDelivery.beginTrackingLevel(stranger, fixture.level));
            fixture.clearFatal();
            assertNull(fixture.players().get(stranger.connection));

            // Carpet's /player <name> shadow: inside placeNewPlayer, before addNewPlayer, the fake
            // listener's teleport moves the new player (a same-UUID player is still in the level).
            // A section or ignored-state change there reaches updateChunkTracking and marks the
            // view on Main before the listener's first membership. Vanilla records the marks in
            // the new sender; the session opens here and the membership continues from it.
            fixture.physicalMain(fixture.level);
            long key = fixture.chunk.position.pack();
            ChunkDelivery.track(stranger, fixture.chunk);
            assertNull(field(RegionScheduler.class, "orphanFatalFailure").get(null));
            ChunkDelivery.PlayerState session = fixture.players().get(stranger.connection);
            assertNotNull(session, "the pre-membership mark on Main opens the session");
            assertSame(stranger, session.player);
            assertSame(fixture.level, session.level);
            ChunkDelivery.Rec premark = session.records.get(key);
            assertNotNull(premark);
            assertTrue(ChunkDelivery.isPending(stranger, key));
            long connGen = session.connGen;
            long trackingGen = session.trackingGen.get();

            // addNewPlayer -> updatePlayerStatus(true): a no-op rebind of the same session.
            ChunkDelivery.beginTrackingLevel(stranger, fixture.level);
            assertSame(session, fixture.players().get(stranger.connection));
            assertEquals(connGen, session.connGen);
            assertEquals(trackingGen, session.trackingGen.get(), "no level transition");
            assertSame(premark, session.records.get(key), "the membership keeps the pre-membership mark");
            assertFalse(premark.isTerminal());
            // Vanilla's membership resets the view to EMPTY and marks it again: the unsent
            // record is replaced, one live record per key, nothing cancelled or forgotten.
            ChunkDelivery.track(stranger, fixture.chunk);
            ChunkDelivery.Rec remark = session.records.get(key);
            assertNotSame(premark, remark);
            assertEquals(ChunkDelivery.St.REPLACED, premark.st);
            assertFalse(remark.isTerminal());
            assertEquals(1, session.records.values().stream().filter(r -> !r.isTerminal()).count());
            assertTrue(ChunkDelivery.isPending(stranger, key));
            ChunkDelivery.quit(stranger);

            // A disconnected player's pre-membership mark retires its listener instead.
            TestPlayer gone = fixture.returningPlayer(fixture.allocateListener());
            field(ServerPlayer.class, "disconnected").setBoolean(gone, true);
            ChunkDelivery.track(gone, fixture.chunk);
            assertNull(fixture.players().get(gone.connection));
            assertTrue(((TestListener) gone.connection).deliveryRetired);
            assertNull(field(RegionScheduler.class, "orphanFatalFailure").get(null));

            // A mark for a player without a play listener has nothing to deliver to: fail loud.
            TestPlayer detached = fixture.allocate(TestPlayer.class);
            detached.localLevel = fixture.level;
            var detachedFailure = assertThrows(IllegalStateException.class,
                    () -> ChunkDelivery.track(detached, fixture.chunk));
            assertTrue(detachedFailure.getMessage().contains("without a play listener"),
                    detachedFailure.getMessage());
            fixture.clearFatal();
            // Its membership (vanilla would fail on its first mark) is ignored.
            ChunkDelivery.beginTrackingLevel(detached, fixture.level);
        }
    }

    @Test
    void membershipAfterRetirementCreatesNoSession() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.physicalMain(fixture.level);
            // Disconnect: a deferred membership (Nether outbox, mod callback) after quit.
            ChunkDelivery.quit(fixture.player);
            assertTrue(fixture.listener.deliveryRetired);
            ChunkDelivery.beginTrackingLevel(fixture.player, fixture.level);
            assertNull(fixture.players().get(fixture.listener), "quit's session came back");
            ChunkDelivery.track(fixture.player, fixture.chunk);
            assertNull(fixture.players().get(fixture.listener), "a late mark of a retired listener is ignored");
            assertFalse(ChunkDelivery.untrack(fixture.player, fixture.chunk.position));
            assertFalse(ChunkDelivery.isPending(fixture.player, fixture.chunk.position.pack()));

            // Reconfiguration: the same after leaveForConfiguration.
            TestPlayer returning = fixture.returningPlayer(fixture.allocateListener());
            assertNotNull(fixture.begin(returning));
            field(ServerPlayer.class, "disconnected").setBoolean(returning, true);
            ChunkDelivery.leaveForConfiguration(returning);
            ChunkDelivery.beginTrackingLevel(returning, fixture.level);
            ChunkDelivery.track(returning, fixture.chunk);
            assertNull(fixture.players().get(returning.connection), "leaveForConfiguration's session came back");

            // A disconnected player whose listener never began a session (no tombstone).
            TestPlayer gone = fixture.returningPlayer(fixture.allocateListener());
            field(ServerPlayer.class, "disconnected").setBoolean(gone, true);
            ChunkDelivery.beginTrackingLevel(gone, fixture.level);
            assertNull(fixture.players().get(gone.connection));
            assertTrue(((TestListener) gone.connection).deliveryRetired, "the declined listener is retired");
            ChunkDelivery.track(gone, fixture.chunk);
            assertNull(field(RegionScheduler.class, "orphanFatalFailure").get(null),
                    "vanilla's marks after the declined membership are ignored, not fatal");
            assertNull(fixture.players().get(gone.connection));
        }
    }

    @Test
    void aMembershipOfAnotherLevelOpensTheSessionInThePlayersLevelWithoutATransition() throws Exception {
        try (Fixture fixture = new Fixture()) {
            // A captured Nether join replayed after the player moved on, or a mod's membership
            // of a map the player is not in: the session is born in the player's level, and a
            // membership of another level neither rebinds nor switches it.
            TestLevel elsewhere = fixture.allocate(TestLevel.class);
            fixture.physicalMain(elsewhere);
            TestPlayer stranger = fixture.returningPlayer(fixture.allocateListener());
            ChunkDelivery.beginTrackingLevel(stranger, elsewhere);
            ChunkDelivery.PlayerState session = fixture.players().get(stranger.connection);
            assertNotNull(session);
            assertSame(fixture.level, session.level, "born in the player's level");
            long trackingGen = session.trackingGen.get();
            ChunkDelivery.track(stranger, fixture.chunk);
            ChunkDelivery.Rec live = session.records.get(fixture.chunk.position.pack());
            assertNotNull(live);
            ChunkDelivery.beginTrackingLevel(stranger, elsewhere);
            assertSame(fixture.level, session.level, "no transition to a level the player is not in");
            assertEquals(trackingGen, session.trackingGen.get());
            assertFalse(live.isTerminal());
            assertNull(field(RegionScheduler.class, "orphanFatalFailure").get(null));
            ChunkDelivery.quit(stranger);
        }
    }

    @Test
    void aMembershipOfADisconnectedPlayerRetiresItsExistingSession() throws Exception {
        try (Fixture fixture = new Fixture()) {
            // A tracked player left the world without onDisconnect (a mod calling disconnect()),
            // then a deferred updatePlayerStatus(true) replays its membership.
            ChunkDelivery.Rec live = fixture.ready();
            long key = fixture.chunk.position.pack();
            field(ServerPlayer.class, "disconnected").setBoolean(fixture.player, true);
            fixture.physicalMain(fixture.level);
            ChunkDelivery.beginTrackingLevel(fixture.player, fixture.level);
            assertNull(fixture.players().get(fixture.listener), "the session must not survive the membership");
            assertTrue(fixture.state.closed);
            assertTrue(fixture.listener.deliveryRetired);
            assertTrue(live.isTerminal());
            assertTrue(fixture.state.outstanding.isEmpty());
            // Vanilla's marks of that membership find the tombstone.
            ChunkDelivery.track(fixture.player, fixture.chunk);
            assertNull(fixture.players().get(fixture.listener));
            assertFalse(ChunkDelivery.isPending(fixture.player, key));
            assertNull(field(RegionScheduler.class, "orphanFatalFailure").get(null));
        }
    }

    @Test
    void trackRacingQuitLeavesNeitherASessionNorALiveRecord() throws Exception {
        try (Fixture fixture = new Fixture()) {
            List<TestChunk> chunks = new ArrayList<>();
            for (int i = 0; i < 16; i++) chunks.add(fixture.chunkAt(100 + i, -7));
            var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
            try {
                for (int round = 0; round < 2_000; round++) {
                    TestPlayer login = fixture.returningPlayer(fixture.allocateListener());
                    ChunkDelivery.PlayerState session = fixture.begin(login);
                    List<ChunkDelivery.Rec> seen = java.util.Collections.synchronizedList(new ArrayList<>());
                    var start = new java.util.concurrent.CyclicBarrier(2);
                    Future<?> island = executor.submit(() -> {
                        start.await();
                        for (TestChunk chunk : chunks) {
                            ChunkDelivery.track(login, chunk);
                            ChunkDelivery.Rec rec = session.records.get(chunk.position.pack());
                            if (rec != null) seen.add(rec);
                        }
                        return null;
                    });
                    Future<?> main = executor.submit(() -> {
                        start.await();
                        ChunkDelivery.quit(login);
                        return null;
                    });
                    island.get(5, TimeUnit.SECONDS);
                    main.get(5, TimeUnit.SECONDS);
                    assertNull(fixture.players().get(login.connection), "round " + round + ": session came back");
                    assertTrue(session.closed);
                    for (ChunkDelivery.Rec rec : session.records.values()) {
                        assertTrue(rec.isTerminal(), "round " + round + ": a mark outlived the sweep " + rec.st);
                    }
                    for (ChunkDelivery.Rec rec : seen) {
                        assertTrue(rec.isTerminal(), "round " + round + ": unretired record " + rec.st);
                    }
                }
            } finally {
                executor.shutdownNow();
            }
        }
    }

    @Test
    void respawnRebindsTheSenderBeforeTheFirstMarkAndRejectsTheOldPlayer() throws Exception {
        try (Fixture fixture = new Fixture()) {
            TestPlayer replacement = fixture.allocate(TestPlayer.class);
            replacement.localLevel = fixture.level;
            replacement.connection = fixture.listener;
            field(Entity.class, "uuid").set(replacement, fixture.player.getUUID());
            // The rebind is a Main edge too: off Main it publishes a fatal and changes nothing.
            var offMain = assertThrows(IllegalStateException.class,
                    () -> ChunkDelivery.beginTrackingLevel(replacement, fixture.level));
            assertSame(offMain, field(RegionScheduler.class, "orphanFatalFailure").get(null));
            fixture.clearFatal();
            assertSame(fixture.player, fixture.state.player, "a refused rebind changes nothing");
            fixture.physicalMain(fixture.level);
            // PlayerList adds the replacement before the packet listener swaps its player field.
            ChunkDelivery.beginTrackingLevel(replacement, fixture.level);
            ChunkDelivery.track(replacement, fixture.chunk);
            ChunkDelivery.Rec live = fixture.state.records.get(fixture.chunk.position.pack());
            assertNotNull(live);
            ChunkDelivery.track(fixture.player, fixture.chunk);
            assertSame(live, fixture.state.records.get(fixture.chunk.position.pack()));
            assertTrue(ChunkDelivery.isPending(replacement, fixture.chunk.position.pack()));
        }
    }

    @Test
    void aRespawnedPredecessorCannotDropTheNewPlayersChunks() throws Exception {
        try (Fixture fixture = new Fixture()) {
            ChunkDelivery.Rec sentToOld = fixture.ready();
            fixture.listener.release.countDown();
            ChunkDelivery.sendNextChunks(fixture.player, fixture.level, 1);
            fixture.awaitReceipts();

            TestPlayer replacement = fixture.allocate(TestPlayer.class);
            replacement.localLevel = fixture.level;
            replacement.connection = fixture.listener;
            field(Entity.class, "uuid").set(replacement, fixture.player.getUUID());
            field(Entity.class, "chunkPosition").set(replacement, fixture.chunk.position);
            // Vanilla's removal dropped the old view, then the replacement joined its map.
            assertTrue(ChunkDelivery.untrack(fixture.player, fixture.chunk.position));
            assertTrue(sentToOld.isTerminal());
            fixture.physicalMain(fixture.level);
            ChunkDelivery.beginTrackingLevel(replacement, fixture.level);
            fixture.listener.player = replacement;
            ChunkDelivery.track(replacement, fixture.chunk);
            long key = fixture.chunk.position.pack();
            ChunkDelivery.Rec live = fixture.state.records.get(key);
            assertNotNull(live);

            var failure = assertThrows(IllegalStateException.class,
                    () -> ChunkDelivery.untrack(fixture.player, fixture.chunk.position));
            assertTrue(failure.getMessage().contains("predecessor"), failure.getMessage());
            fixture.clearFatal();
            assertSame(live, fixture.state.records.get(key), "the new player's record survives");
            assertFalse(live.isTerminal());

            // isPending is listener-scoped, like vanilla's player-less isPending(long).
            assertTrue(ChunkDelivery.isPending(fixture.player, key));

            // What had to follow a chunk sent to the predecessor is not sent to the new player.
            fixture.state.pendingChunkSent.add(new VanillaChunkSends.SentChunk(live, fixture.chunk, null, fixture.player));
            VanillaChunkSends.follow(replacement, fixture.level, sent -> org.junit.jupiter.api.Assertions.fail());
            assertTrue(fixture.state.pendingChunkSent.isEmpty());

            // The teardown is the listener's: even naming the predecessor it retires the session.
            ChunkDelivery.quit(fixture.player);
            assertTrue(fixture.state.closed);
            assertNull(fixture.players().get(fixture.listener));
            assertTrue(live.isTerminal());
        }
    }

    @Test
    void serverStopRetiresEverySession() throws Exception {
        try (Fixture fixture = new Fixture()) {
            ChunkDelivery.Rec ready = fixture.ready();
            TestPlayer other = fixture.returningPlayer(fixture.allocateListener());
            ChunkDelivery.PlayerState otherSession = fixture.begin(other);
            ChunkDelivery.track(other, fixture.chunk);
            // A stop that fail-stops before ServerLevel.close() never reaches dropLevelCache:
            // the stop retirement drops the snapshots and their budget charge itself.
            AtomicLong cacheBytes = (AtomicLong) field(ChunkDelivery.class, "CACHE_BYTES").get(null);
            long bytesBefore = cacheBytes.get();
            fixture.publish(fixture.chunkAt(40, 40).position.pack(), fixture.entry(0L));
            assertFalse(fixture.cache().isEmpty());
            assertTrue(cacheBytes.get() > bytesBefore);
            fixture.state.pendingChunkSent.add(new VanillaChunkSends.SentChunk(ready, fixture.chunk, null, fixture.player));

            fixture.physicalMain(fixture.level);
            ChunkDelivery.retireAllForServerStop();
            assertNull(fixture.cache(), "no level's snapshots outlive the stop");
            assertEquals(0L, cacheBytes.get());
            assertTrue(fixture.state.pendingChunkSent.isEmpty(), "what follows its chunks dies with the session");
            ChunkDelivery.dropLevelCache(fixture.level);
            assertEquals(0L, cacheBytes.get(), "a later level close finds nothing to subtract");
            assertNull(fixture.players().get(fixture.listener));
            assertNull(fixture.players().get(other.connection));
            assertTrue(fixture.state.closed);
            assertTrue(otherSession.closed);
            assertTrue(ready.isTerminal());
            assertTrue(fixture.listener.deliveryRetired);
            // Vanilla's shutdown disconnects and late marks come afterwards.
            ChunkDelivery.track(fixture.player, fixture.chunk);
            ChunkDelivery.beginTrackingLevel(other, fixture.level);
            ChunkDelivery.quit(other);
            assertNull(fixture.players().get(fixture.listener));
            assertNull(fixture.players().get(other.connection));
        }
    }

    @Test
    void mainDimensionTransitionPreservesOldAckAfterWorkerRefusal() throws Exception {
        try (Fixture fixture = new Fixture()) {
            ChunkDelivery.Rec old = fixture.ready();
            fixture.listener.release.countDown();
            ChunkDelivery.sendNextChunks(fixture.player, fixture.level, 1);
            fixture.awaitReceipts();
            assertEquals(1, ChunkDelivery.applyCompletedChunkBatch(fixture.player));
            TestChunk unsent = fixture.allocate(TestChunk.class);
            unsent.localLevel = fixture.level;
            unsent.position = new ChunkPos(-3, 4);
            ChunkDelivery.track(fixture.player, unsent);
            assertTrue(ChunkDelivery.isPending(fixture.player, unsent.position.pack()));

            TestLevel destination = fixture.allocate(TestLevel.class);
            var server = fixture.allocate(com.axalotl.fabrolia.common.regions.TestDedicatedServer.class);
            field(net.minecraft.server.MinecraftServer.class, "serverThread")
                    .set(server, Thread.currentThread());
            field(ServerLevel.class, "server").set(destination, server);
            TestChunk destinationChunk = fixture.allocate(TestChunk.class);
            destinationChunk.localLevel = destination;
            destinationChunk.position = fixture.chunk.position;
            destinationChunk.fence = new ChunkWriteEnqueueFence();
            destination.source = fixture.allocate(TestChunkSource.class);
            destination.source.chunk = destinationChunk;
            fixture.player.localLevel = destination;
            FutureTask<Void> transition = new FutureTask<>(() -> {
                assertThrows(IllegalStateException.class,
                        () -> ChunkDelivery.beginTrackingLevel(fixture.player, destination));
                ChunkDelivery.track(fixture.player, destinationChunk);
                return null;
            });
            Thread worker = new Thread(transition, "chunk-delivery-portal-worker");
            worker.start();
            try {
                var failure = assertThrows(java.util.concurrent.ExecutionException.class,
                        () -> transition.get(5, TimeUnit.SECONDS));
                assertInstanceOf(IllegalStateException.class, failure.getCause());
            } finally {
                worker.join(5_000);
                assertFalse(worker.isAlive());
            }
            // The worker's membership and its level-changing mark both published a fatal
            // (vanilla future callbacks would swallow a bare throw).
            assertNotNull(field(RegionScheduler.class, "orphanFatalFailure").get(null));
            fixture.clearFatal();

            assertEquals(ChunkDelivery.St.ENQUEUED, old.st, "a refused worker must not start the sweep");
            assertTrue(ChunkDelivery.isPending(fixture.player, unsent.position.pack()));
            ChunkDelivery.beginTrackingLevel(fixture.player, destination);
            assertEquals(1, fixture.state.outstanding.size(), "the old world's ACK is still owed");
            assertFalse(ChunkDelivery.isPending(fixture.player, unsent.position.pack()),
                    "membership must retire old-world keys even with an empty destination view");

            FutureTask<Void> firstMark = new FutureTask<>(() -> {
                ChunkDelivery.track(fixture.player, destinationChunk);
                return null;
            });
            Thread.ofPlatform().daemon().start(firstMark);
            firstMark.get(5, TimeUnit.SECONDS);
            ChunkDelivery.Rec tracked = fixture.state.records.get(destinationChunk.position.pack());
            assertNotNull(tracked);
            ChunkDelivery.beginTrackingLevel(fixture.player, destination);
            ChunkDelivery.track(fixture.player, fixture.chunk);
            assertSame(tracked, fixture.state.records.get(destinationChunk.position.pack()),
                    "duplicate join or a stale ready callback from the source must not replace this chunk");
            ChunkDelivery.Rec successor = fixture.sealTracked(destinationChunk);
            assertTrue(ChunkDelivery.isPending(fixture.player, destinationChunk.position.pack()));
            net.minecraft.network.protocol.Packet<?> expected = successor.entry.packet;
            fixture.listener.packets.clear();
            ChunkDelivery.sendNextChunks(fixture.player, destination, 1);
            fixture.awaitReceipts();
            assertEquals(3, fixture.listener.packets.size());
            assertSame(ClientboundChunkBatchStartPacket.INSTANCE, fixture.listener.packets.get(0));
            assertSame(expected, fixture.listener.packets.get(1));
            assertEquals(1, assertInstanceOf(ClientboundChunkBatchFinishedPacket.class,
                    fixture.listener.packets.get(2)).batchSize());
            assertEquals(1, ChunkDelivery.applyCompletedChunkBatch(fixture.player));
            ChunkDelivery.onAck(fixture.player);
            assertNotEquals(ChunkDelivery.St.ACKNOWLEDGED, successor.st,
                    "the old-world ACK must not consume the new-world batch");
            ChunkDelivery.onAck(fixture.player);
            assertEquals(ChunkDelivery.St.ACKNOWLEDGED, successor.st);
            assertTrue(fixture.state.outstanding.isEmpty());
            assertEquals(ChunkDelivery.St.CANCELLED, old.st);
        }
    }

    @Test
    void updateDuringSnapshotCopyCannotBeStampedAsTheNewGeneration() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.physicalMain(fixture.level);
            fixture.async(Map.of(fixture.chunk.position, new IslandRegistry.PIsland(1, 0)));
            ChunkDelivery.track(fixture.player, fixture.chunk);
            var record = fixture.state.records.get(fixture.chunk.position.pack());
            long beforeCopy = fixture.chunk.fabrolia$writeGen();
            var stalePacket = fixture.allocate(ClientboundLevelChunkWithLightPacket.class);
            fixture.chunk.fabrolia$bumpWriteGen();
            var staleEntry = new ChunkDelivery.Entry(
                    fixture.chunk, beforeCopy, stalePacket);
            staleEntry.refs.incrementAndGet();
            record.entry = staleEntry;
            assertTrue(record.cas(ChunkDelivery.St.TRACKED, ChunkDelivery.St.READY));
            fixture.listener.release.countDown();
            ChunkDelivery.sendNextChunks(fixture.player, fixture.level, 1);
            fixture.awaitReceipts();
            assertTrue(fixture.listener.packets.isEmpty(),
                    "a write during the copy must reject the old payload");
            assertEquals(0, ChunkDelivery.applyCompletedChunkBatch(fixture.player));
            assertTrue(fixture.state.outstanding.isEmpty());

            var fresh = fixture.ready();
            ChunkDelivery.sendNextChunks(fixture.player, fixture.level, 1);
            fixture.awaitReceipts();
            assertSame(fresh.entry.packet, fixture.listener.packets.get(1));
            assertEquals(1, ChunkDelivery.applyCompletedChunkBatch(fixture.player));
            ChunkDelivery.onAck(fixture.player);
            assertEquals(ChunkDelivery.St.ACKNOWLEDGED, fresh.st);
        }
    }

    /**
     * A cached seal older than the record's mailbox lease is the payload lease()
     * already rejected. Adopting it counted a false fence failure per sender
     * pass, and three of those forced a fenced Main build (a Main claim on the
     * island) for a chunk that was merely waiting one owner unit for its seal.
     */
    @Test
    void requestedRecordWaitsForItsOwnSealInsteadOfFailingOnAnOlderOne() throws Exception {
        try (Fixture fixture = new Fixture()) {
            long key = fixture.chunk.position.pack();
            ChunkDelivery.Entry older = fixture.entry(fixture.chunk.fabrolia$writeGen());
            fixture.publish(key, older);
            fixture.chunk.fabrolia$bumpWriteGen();
            ChunkDelivery.Rec record = fixture.requested();

            ArrayList<ChunkDelivery.Reservation> selected = new ArrayList<>();
            for (int pass = 0; pass < ChunkDelivery.ESCALATE_AFTER + 1; pass++) {
                fixture.select(record, selected);
            }
            assertEquals(ChunkDelivery.St.REQUESTED, record.st);
            assertEquals(0, record.fenceFails);
            assertEquals(0, fixture.state.retriesFence);
            assertEquals(0, older.refs.get(), "the older seal is never adopted");
            assertTrue(selected.isEmpty());

            ChunkDelivery.Entry answer = fixture.entry(fixture.chunk.fabrolia$writeGen());
            fixture.publish(key, answer);
            fixture.select(record, selected);
            assertEquals(1, selected.size(), "the seal built for this request is adopted");
            assertSame(answer, selected.get(0).entry);
            selected.get(0).rollback();
        }
    }

    /** Under /tick freeze no unit seals: waiting for one cost every teleport a second. */
    @Test
    void frozenServerDoesNotWaitForAnOwnersSeal() throws Exception {
        try (Fixture fixture = new Fixture()) {
            ChunkDelivery.Entry unwritten = fixture.entry(fixture.chunk.fabrolia$writeGen());
            fixture.publish(fixture.chunk.position.pack(), unwritten);
            ChunkDelivery.Rec record = fixture.requested();
            ArrayList<ChunkDelivery.Reservation> selected = new ArrayList<>();
            fixture.select(record, selected);
            assertEquals(ChunkDelivery.St.REQUESTED, record.st, "a running owner answers within its unit");

            fixture.level.rate.setFrozen(true);
            fixture.level.rate.tick();
            fixture.select(record, selected);
            assertEquals(1, selected.size(), "leased again at once, and the packet still fits");
            assertSame(unwritten, selected.get(0).entry);
            assertEquals(0, record.fenceFails);
            assertEquals(0, fixture.state.requestedTimeouts);
            selected.get(0).rollback();
        }
    }

    /**
     * The REQUESTED bound exists for owners that never seal. A sender paused
     * past it (unacked-batch cap) must adopt the seal that already answered,
     * not escalate to a fenced Main rebuild of the same chunk.
     */
    @Test
    void answeredRequestIsAdoptedEvenPastTheEscalationBound() throws Exception {
        try (Fixture fixture = new Fixture()) {
            ChunkDelivery.Rec record = fixture.requested();
            ChunkDelivery.Entry answer = fixture.entry(fixture.chunk.fabrolia$writeGen());
            fixture.publish(fixture.chunk.position.pack(), answer);
            record.stateNanos = System.nanoTime() - 2 * ChunkDelivery.REQUESTED_TIMEOUT_NANOS;

            ArrayList<ChunkDelivery.Reservation> selected = new ArrayList<>();
            fixture.select(record, selected);
            assertEquals(1, selected.size());
            assertSame(answer, selected.get(0).entry);
            assertEquals(0, fixture.state.requestedTimeouts);
            selected.get(0).rollback();
        }
    }

    /** Dead shared snapshots (chunk gone or written since the seal) are dropped;
     *  referenced, young and still-reusable ones stay. */
    @Test
    void pruneDropsOnlyUnreferencedSnapshotsNoRequestCanUse() throws Exception {
        try (Fixture fixture = new Fixture()) {
            // Only the fixture chunk's own position resolves to a loaded chunk.
            long live = fixture.chunk.position.pack();
            long unloaded = new ChunkPos(-3, 5).pack();
            long referenced = new ChunkPos(-5, 5).pack();
            long young = new ChunkPos(-6, 5).pack();
            long generation = fixture.chunk.fabrolia$writeGen();
            ChunkDelivery.Entry reusable = fixture.aged(fixture.entry(generation));
            ChunkDelivery.Entry gone = fixture.aged(fixture.entry(generation));
            ChunkDelivery.Entry held = fixture.aged(fixture.entry(generation));
            held.refs.incrementAndGet();
            ChunkDelivery.Entry fresh = fixture.entry(generation);
            fixture.publish(live, reusable);
            fixture.publish(unloaded, gone);
            fixture.publish(referenced, held);
            fixture.publish(young, fresh);

            ChunkDelivery.pruneDeadSnapshots();
            var cache = fixture.cache();
            assertSame(reusable, cache.get(live), "loaded and unwritten: still reusable");
            assertFalse(cache.containsKey(unloaded));
            assertSame(held, cache.get(referenced), "a record still owns this payload");
            assertSame(fresh, cache.get(young), "may still answer a REQUESTED record");

            // Written since seal at a loaded position: the live chunk matches,
            // only the write generation tells the payload is unusable.
            fixture.chunk.fabrolia$bumpWriteGen();
            ChunkDelivery.pruneDeadSnapshots();
            assertFalse(cache.containsKey(live));
        }
    }

    @Test
    void escalatedClockChunkQueuesMainComebackAndSendsWhenIslandYieldsWithoutFencing() throws Exception {
        try (Fixture f = new Fixture()) {
            f.physicalMain(f.level);
            var tasks = new java.util.concurrent.ConcurrentLinkedQueue<Runnable>();
            field(net.minecraft.util.thread.BlockableEventLoop.class, "pendingRunnables")
                    .set(f.level.getServer(), tasks);
            var island = new IslandRegistry.PIsland(1, 0);
            TestChunk far = f.chunkAt(f.chunk.position.x() + 1, f.chunk.position.z());
            f.packable(f.chunk);
            f.packable(far);
            f.level.source.extra = Map.of(far.position.pack(), far);
            f.async(Map.of(f.chunk.position, island, far.position, island));

            var sender = f.allocate(TestOwedSender.class);
            sender.onOwed = player -> ChunkDelivery.sendNextChunks(player, f.level, 1);
            field(ServerGamePacketListenerImpl.class, "chunkSender").set(f.listener, sender);
            f.listener.release.countDown();

            ChunkDelivery.track(f.player, f.chunk);
            ChunkDelivery.Rec clockRec = f.state.records.get(f.chunk.position.pack());
            f.ready(far);

            // Busy island holds its claim throughout the regular passes.
            island.unitClaim.set(true);
            try {
                // First pass leases the clock chunk; simulate 3 stale seals (clock bumps after every seal).
                ChunkDelivery.sendNextChunks(f.player, f.level, 1);
                assertEquals(ChunkDelivery.St.REQUESTED, clockRec.st);
                for (int i = 1; i <= ChunkDelivery.ESCALATE_AFTER; i++) {
                    // Finish any batch that went out to far before the next pass.
                    f.awaitReceipts();
                    ChunkDelivery.applyCompletedChunkBatch(f.player);
                    long sealedGen = f.chunk.fabrolia$sealWriteGen();
                    f.publish(f.chunk.position.pack(), f.entry(sealedGen));
                    f.chunk.fabrolia$bumpWriteGen();
                    ChunkDelivery.sendNextChunks(f.player, f.level, 1);
                    assertEquals(i, clockRec.fenceFails, "pass " + i);
                    assertEquals(ChunkDelivery.St.REQUESTED, clockRec.st,
                            "stale seal must re-lease immediately on pass " + i + " instead of locking parity");
                }
                assertNotNull(f.state.owed, "escalated clock chunk on busy island must ask Main to come back");
                assertEquals(0L, f.state.owedSinceNanos, "clock escalation must never arm the all-island mod fence");
                // The waiting clock chunk keeps its place in the batch: farChunk must not take its slot.
                int packetsBeforeOwed = f.listener.packets.size();
                ChunkDelivery.Rec far2 = f.ready(far);
                ChunkDelivery.sendNextChunks(f.player, f.level, 1);
                f.awaitReceipts();
                assertEquals(packetsBeforeOwed, f.listener.packets.size(),
                        "a farther ready chunk must not jump ahead of the escalated clock chunk");
                assertEquals(ChunkDelivery.St.READY, far2.st);

                // Even if the island's last seal is again stale when Main claims the island, the owed pass builds it.
                long staleGen = f.chunk.fabrolia$sealWriteGen();
                f.publish(f.chunk.position.pack(), f.entry(staleGen));
                f.chunk.fabrolia$bumpWriteGen();
            } finally {
                island.unitClaim.set(false);
            }

            // Island yielded: Main's scheduled tracking drain claims the island and runs Owed -> sendNextChunks.
            assertFalse(tasks.isEmpty(), "comeBackWhenIdle must schedule Main's tracking drain");
            for (Runnable task; (task = tasks.poll()) != null; ) task.run();
            f.awaitReceipts();
            assertEquals(1, ChunkDelivery.applyCompletedChunkBatch(f.player));
            assertEquals(ChunkDelivery.St.ENQUEUED, clockRec.st);
            assertEquals(0, clockRec.fenceFails);
            assertNull(f.state.owed);
            assertEquals(0L, f.state.owedSinceNanos);
            assertTrue(f.listener.packets.stream()
                    .anyMatch(p -> p instanceof ClientboundLevelChunkWithLightPacket cp
                            && cp.x() == f.chunk.position.x() && cp.z() == f.chunk.position.z()));
            RegionScheduler.cancelQueuedMainTracking(null);
        }
    }

    @Test
    void sendOwedCommitsFinishedBatchWithoutRefillingQuotaAndSendsWaitingChunk() throws Exception {
        try (Fixture f = new Fixture()) {
            f.physicalMain(f.level);
            var tasks = new java.util.concurrent.ConcurrentLinkedQueue<Runnable>();
            field(net.minecraft.util.thread.BlockableEventLoop.class, "pendingRunnables")
                    .set(f.level.getServer(), tasks);
            var island = new IslandRegistry.PIsland(1, 0);
            TestChunk far = f.chunkAt(f.chunk.position.x() + 1, f.chunk.position.z());
            f.packable(f.chunk);
            f.packable(far);
            f.level.source.extra = Map.of(far.position.pack(), far);
            f.async(Map.of(f.chunk.position, island, far.position, island));

            class Sender extends com.axalotl.fabrolia.common.mixin.server.FabroliaPlayerChunkSenderMixin {}
            Sender sender = new Sender();
            Class<?> mixin = Sender.class.getSuperclass();
            field(mixin, "batchQuota").setFloat(sender, 2.0f);
            field(mixin, "desiredChunksPerTick").setFloat(sender, 9.0f);
            field(mixin, "maxUnacknowledgedBatches").setInt(sender, 10);
            f.listener.release.countDown();

            // Clock chunk escalates on a busy island and keeps 1 of the 2 quota slots; far chunk takes the other.
            ChunkDelivery.track(f.player, f.chunk);
            ChunkDelivery.Rec clockRec = f.state.records.get(f.chunk.position.pack());
            clockRec.fenceFails = ChunkDelivery.ESCALATE_AFTER;
            f.ready(far);
            island.unitClaim.set(true);
            try {
                ChunkDelivery.sendNextChunks(f.player, f.level, 2);
                f.awaitReceipts();
                assertNotNull(f.state.activePublication, "far chunk batch is finished and awaiting Main commit");
                assertNotNull(f.state.owed, "clock chunk scheduled Main comeback");
            } finally {
                island.unitClaim.set(false);
            }

            // Owed pass commits the finished far batch (quota 2 -> 1, NO +9 refill) and immediately sends clockRec.
            assertTrue(IslandCommands.mainClaimScoped(island));
            try {
                sender.fabrolia$sendOwed(f.player);
            } finally {
                IslandCommands.mainRelease(island);
            }
            assertEquals(1.0f, field(mixin, "batchQuota").getFloat(sender),
                    "sendOwed must deduct the committed batch without refilling the per-tick quota");
            assertEquals(1, field(mixin, "unacknowledgedBatches").getInt(sender));
            f.awaitReceipts();
            assertEquals(1, ChunkDelivery.applyCompletedChunkBatch(f.player));
            assertEquals(ChunkDelivery.St.ENQUEUED, clockRec.st);
            RegionScheduler.cancelQueuedMainTracking(null);
            for (Runnable task; (task = tasks.poll()) != null; ) task.run();
        }
    }

    private static final class Fixture implements AutoCloseable {
        final sun.misc.Unsafe unsafe;
        final DefaultEventLoop eventLoop = new DefaultEventLoop();
        final Map<String, Object> schedulerGlobals = new LinkedHashMap<>();
        final Map<AtomicLong, Long> counters = new LinkedHashMap<>();
        final TestLevel level;
        final TestChunk chunk;
        final TestPlayer player;
        final TestListener listener;
        final ChunkDelivery.PlayerState state;

        Fixture() throws Exception {
            unsafe = (sun.misc.Unsafe) field(sun.misc.Unsafe.class, "theUnsafe").get(null);
            level = allocate(TestLevel.class);
            level.rate = new net.minecraft.world.TickRateManager();
            chunk = allocate(TestChunk.class);
            chunk.localLevel = level;
            chunk.position = new ChunkPos(7, 11);
            chunk.fence = new ChunkWriteEnqueueFence();
            level.source = allocate(TestChunkSource.class);
            level.source.chunk = chunk;
            player = allocate(TestPlayer.class);
            player.localLevel = level;
            field(Entity.class, "uuid").set(player, UUID.randomUUID());
            field(Entity.class, "chunkPosition").set(player, chunk.position);
            listener = allocateListener();
            listener.player = player;
            player.connection = listener;
            for (String name : List.of("active", "pool", "transitionPool", "orphanFatalFailure", "server")) {
                schedulerGlobals.put(name, field(RegionScheduler.class, name).get(null));
            }
            for (String name : List.of("CONN_GENS", "BATCH_IDS")) {
                AtomicLong counter = (AtomicLong) field(ChunkDelivery.class, name).get(null);
                counters.put(counter, counter.get());
            }
            field(RegionScheduler.class, "active").set(null, false);
            field(RegionScheduler.class, "pool").set(null, null);
            field(RegionScheduler.class, "transitionPool").set(null, null);
            field(RegionScheduler.class, "orphanFatalFailure").set(null, null);
            state = begin(player);
            assertFalse(eventLoop.inEventLoop(), "Main is not the connection EventLoop");
        }

        <T> T allocate(Class<T> type) throws InstantiationException {
            return type.cast(unsafe.allocateInstance(type));
        }

        /** A second play listener on the same connection's EventLoop (reconfiguration re-entry). */
        TestListener allocateListener() throws ReflectiveOperationException {
            TestListener next = allocate(TestListener.class);
            next.eventLoop = eventLoop;
            next.release = new CountDownLatch(1);
            next.packets = new ArrayList<>();
            next.receipts = new ArrayList<>();
            field(ServerCommonPacketListenerImpl.class, "connection").set(next, new Connection(PacketFlow.SERVERBOUND) {
                @Override public void send(Packet<?> packet, ChannelFutureListener listener, boolean flush) {
                    if (eventLoop.inEventLoop()) next.packets.add(packet);
                    else next.receipts.add(eventLoop.submit(() -> next.packets.add(packet)));
                }
            });
            return next;
        }

        void deliver() throws Exception {
            physicalMain(level);
            ready();
            listener.release.countDown();
            ChunkDelivery.sendNextChunks(player, level, 1);
            awaitReceipts();
            assertEquals(1, ChunkDelivery.applyCompletedChunkBatch(player));
        }

        @SuppressWarnings("unchecked")
        Map<ServerLevel, RegionizedServer> runtimes() throws ReflectiveOperationException {
            return (Map<ServerLevel, RegionizedServer>) field(RegionScheduler.class, "PER_LEVEL").get(null);
        }

        void async(Map<ChunkPos, IslandRegistry.PIsland> owners) throws Exception {
            var grid = new RegionGrid(RegionGrid.DEFAULT_SHIFT);
            var runtime = new RegionizedServer(level, grid);
            runtime.asyncActive = true;
            var cells = new Long2ObjectOpenHashMap<EpochDomain>();
            owners.forEach((pos, owner) -> cells.put(grid.keyFor(pos.pack()), owner.domain));
            field(RegionizedServer.class, "cellDomainSnapshot").set(runtime, cells);
            runtimes().put(level, runtime);
            field(RegionScheduler.class, "server").set(null, level.getServer());
            field(RegionScheduler.class, "active").setBoolean(null, true);
        }

        /** The new ServerPlayer that re-enters under the fixture player's UUID. */
        TestPlayer returningPlayer(TestListener next) throws Exception {
            TestPlayer returning = allocate(TestPlayer.class);
            returning.localLevel = level;
            field(Entity.class, "uuid").set(returning, player.getUUID());
            field(Entity.class, "chunkPosition").set(returning, chunk.position);
            returning.connection = next;
            next.player = returning;
            return returning;
        }

        /** The listener's first ChunkMap membership, on physical Main: creates its session. */
        ChunkDelivery.PlayerState begin(TestPlayer who) throws Exception {
            Field server = field(ServerLevel.class, "server");
            Object previous = server.get(level);
            if (previous == null) physicalMain(level);
            try {
                ChunkDelivery.beginTrackingLevel(who, level);
            } finally {
                if (previous == null) server.set(level, null);
            }
            return players().get(who.connection);
        }

        /** The fail-loud paths publish a fatal; clear it before the test continues. */
        void clearFatal() throws Exception {
            field(RegionScheduler.class, "orphanFatalFailure").set(null, null);
        }

        TestChunk chunkAt(int x, int z) throws Exception {
            TestChunk next = allocate(TestChunk.class);
            next.localLevel = level;
            next.position = new ChunkPos(x, z);
            next.fence = new ChunkWriteEnqueueFence();
            return next;
        }

        void packable(TestChunk target) throws Exception {
            field(net.minecraft.world.level.chunk.ChunkAccess.class, "heightmaps").set(target, Map.of());
            field(net.minecraft.world.level.chunk.ChunkAccess.class, "sections")
                    .set(target, new net.minecraft.world.level.chunk.LevelChunkSection[0]);
            field(net.minecraft.world.level.chunk.ChunkAccess.class, "blockEntities").set(target, Map.of());
        }

        void physicalMain(TestLevel target) throws Exception {
            var server = allocate(TestDedicatedServer.class);
            field(net.minecraft.server.MinecraftServer.class, "serverThread").set(server, Thread.currentThread());
            field(ServerLevel.class, "server").set(target, server);
        }

        @SuppressWarnings("unchecked")
        Map<ServerGamePacketListenerImpl, ChunkDelivery.PlayerState> players() throws Exception {
            return (Map<ServerGamePacketListenerImpl, ChunkDelivery.PlayerState>)
                    field(ChunkDelivery.class, "PLAYERS").get(null);
        }

        ChunkDelivery.Rec ready() throws Exception {
            return ready(chunk);
        }

        ChunkDelivery.Rec ready(TestChunk chunk) throws Exception {
            ChunkDelivery.track(player, chunk);
            return sealTracked(chunk);
        }

        ChunkDelivery.Rec sealTracked(TestChunk chunk) throws Exception {
            return sealTracked(state, chunk);
        }

        ChunkDelivery.Rec sealTracked(ChunkDelivery.PlayerState state, TestChunk chunk) throws Exception {
            ChunkDelivery.Rec record = state.records.get(chunk.position.pack());
            ChunkDelivery.Entry entry = new ChunkDelivery.Entry(chunk, chunk.fabrolia$writeGen(),
                    allocate(ClientboundLevelChunkWithLightPacket.class));
            // Legal sealed-payload boundary; snapshot/codec construction is not
            // the protocol under test. Reference ownership matches adoptSeal.
            entry.refs.incrementAndGet();
            record.entry = entry;
            assertTrue(record.cas(ChunkDelivery.St.TRACKED, ChunkDelivery.St.READY));
            return record;
        }

        ChunkDelivery.Rec requested() throws Exception {
            ChunkDelivery.track(player, chunk);
            ChunkDelivery.Rec record = state.records.get(chunk.position.pack());
            record.leaseNanos = System.nanoTime();
            assertTrue(record.cas(ChunkDelivery.St.TRACKED, ChunkDelivery.St.REQUESTED));
            return record;
        }

        ChunkDelivery.Entry entry(long writeGenAtSeal) throws Exception {
            return new ChunkDelivery.Entry(chunk, writeGenAtSeal,
                    allocate(ClientboundLevelChunkWithLightPacket.class));
        }

        ChunkDelivery.Entry aged(ChunkDelivery.Entry entry) throws Exception {
            field(ChunkDelivery.Entry.class, "builtNanos").setLong(entry,
                    System.nanoTime() - 10_000_000_000L);
            return entry;
        }

        void publish(long key, ChunkDelivery.Entry entry) throws Exception {
            Method publish = ChunkDelivery.class.getDeclaredMethod("publish",
                    ServerLevel.class, long.class, ChunkDelivery.Entry.class);
            publish.setAccessible(true);
            invoke(publish, null, level, key, entry);
        }

        @SuppressWarnings("unchecked")
        Map<Long, ChunkDelivery.Entry> cache() throws Exception {
            var all = (Map<ServerLevel, Map<Long, ChunkDelivery.Entry>>)
                    field(ChunkDelivery.class, "CACHE").get(null);
            return all.get(level);
        }

        void select(ChunkDelivery.Rec record,
                    ArrayList<ChunkDelivery.Reservation> selected) throws Exception {
            Method select = ChunkDelivery.class.getDeclaredMethod("selectCandidate",
                    ServerLevel.class, RegionizedServer.class, ChunkDelivery.PlayerState.class,
                    ChunkDelivery.Rec.class, ArrayList.class);
            select.setAccessible(true);
            invoke(select, null, level, null, state, record, selected);
        }

        void awaitReceipts() throws Exception {
            for (Future<?> receipt : listener.receipts) {
                receipt.get(5, TimeUnit.SECONDS);
            }
        }

        @Override
        public void close() throws Exception {
            listener.release.countDown();
            try {
                eventLoop.shutdownGracefully(0, 5, TimeUnit.SECONDS).get(10, TimeUnit.SECONDS);
            } finally {
                try {
                    ChunkDelivery.quit(player);
                    ChunkDelivery.dropLevelCache(level);
                    runtimes().remove(level);
                } finally {
                    for (Map.Entry<AtomicLong, Long> entry : counters.entrySet()) {
                        entry.getKey().set(entry.getValue());
                    }
                    for (Map.Entry<String, Object> entry : schedulerGlobals.entrySet()) {
                        field(RegionScheduler.class, entry.getKey()).set(null, entry.getValue());
                    }
                }
            }
        }
    }

    private static final class TestListener extends ServerGamePacketListenerImpl
            implements FabroliaFullChunkPublisher, FabroliaChunkForgetPublisher, FabroliaDeliveryListener {
        volatile boolean deliveryRetired;
        DefaultEventLoop eventLoop;
        CountDownLatch release;
        List<Packet<?>> packets;
        List<Future<?>> receipts;
        Runnable onOffer;
        Runnable onForgetOffer;

        private TestListener() { super(null, null, null, null); }

        @Override public void fabrolia$markDeliveryRetired() { deliveryRetired = true; }
        @Override public boolean fabrolia$deliveryRetired() { return deliveryRetired; }

        @Override
        public void fabrolia$enqueueChunkForget(ClientboundForgetLevelChunkPacket packet) {
            if (onForgetOffer != null) onForgetOffer.run();
            receipts.add(eventLoop.submit(() -> send(packet)));
        }

        @Override
        public void fabrolia$enqueueFullChunkBatch(FullChunkBatchPublication publication) {
            assertFalse(eventLoop.inEventLoop());
            if (onOffer != null) {
                Runnable action = onOffer;
                onOffer = null;
                action.run();
            }
            receipts.add(eventLoop.submit(() -> {
                assertTrue(eventLoop.inEventLoop());
                assertTrue(release.await(5, TimeUnit.SECONDS), "Main must release the queued receipt");
                publication.runPublished(this::send);
                return null;
            }));
        }
    }

    private static final class TestPlayer extends ServerPlayer {
        ServerLevel localLevel;
        private TestPlayer() { super(null, null, null, null); }
        @Override public ServerLevel level() { return localLevel; }
        @Override public boolean isAlive() { return true; }
    }

    private static final class ClaimProbeServer extends net.minecraft.server.dedicated.DedicatedServer {
        Runnable beforeClaim;
        BooleanSupplier atChunkClaim;

        private ClaimProbeServer() { super(null, null, null, null, null, null, null, null, null, null); }

        @Override public boolean isSameThread() {
            Runnable action = beforeClaim;
            if (action != null && super.isSameThread() && atChunkClaim.getAsBoolean()) {
                beforeClaim = null;
                action.run();
            }
            return super.isSameThread();
        }
    }

    private static final class TestLevel extends ServerLevel {
        TestChunkSource source;
        net.minecraft.world.TickRateManager rate;
        private TestLevel() { super(null, null, null, null, null, null, null, false); }
        @Override public net.minecraft.world.TickRateManager tickRateManager() { return rate; }
        @Override public ServerChunkCache getChunkSource() { return source; }
        @Override public net.minecraft.world.level.lighting.LevelLightEngine getLightEngine() {
            return net.minecraft.world.level.lighting.LevelLightEngine.EMPTY;
        }
        @Override public net.minecraft.resources.ResourceKey<Level> dimension() { return Level.OVERWORLD; }
    }

    private static final class TestChunkSource extends ServerChunkCache {
        TestChunk chunk;
        Map<Long, TestChunk> extra;
        private TestChunkSource() {
            super(null, null, null, null, Runnable::run, null, 0, 0, false, null);
        }
        @Override public LevelChunk getChunkNow(int x, int z) {
            if (chunk.position.x() == x && chunk.position.z() == z) return chunk;
            return extra == null ? null : extra.get(ChunkPos.pack(x, z));
        }
    }

    private static final class TestOwedSender extends net.minecraft.server.network.PlayerChunkSender
            implements FabroliaSenderPlayer {
        java.util.function.Consumer<ServerPlayer> onOwed;
        private TestOwedSender() { super(false); }
        @Override public void fabrolia$setPlayer(ServerPlayer player) {}
        @Override public ServerPlayer fabrolia$player() { return null; }
        @Override public void fabrolia$enqueueChunkBatchAckBits(int desiredChunksPerTickBits) {}
        @Override public void fabrolia$discardChunkBatchAcks() {}
        @Override public ChunkSendBody fabrolia$sendBody() { return null; }
        @Override public void fabrolia$sendOwed(ServerPlayer player) { if (onOwed != null) onOwed.accept(player); }
    }

    private static final class TestChunk extends LevelChunk implements FabroliaWriteGen {
        ServerLevel localLevel;
        ChunkPos position;
        ChunkWriteEnqueueFence fence;
        private TestChunk() { super(null, new ChunkPos(0, 0)); }
        @Override public Level getLevel() { return localLevel; }
        @Override public ChunkPos getPos() { return position; }
        @Override public long fabrolia$writeGen() { return fence.generation(); }
        @Override public void fabrolia$bumpWriteGen() { fence.bump(); }
        @Override public long fabrolia$sealWriteGen() { return fence.sealGeneration(); }
        @Override public void fabrolia$announceChange() { fence.announceChange(); }
        @Override public boolean fabrolia$tryReserveFullChunkEnqueue(long generation) {
            return fence.tryReserveEnqueue(generation);
        }
        @Override public void fabrolia$releaseFullChunkEnqueue(long generation) {
            fence.releaseEnqueue(generation);
        }
    }
}
