package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.regions.ChunkDelivery.St;
import com.axalotl.fabrolia.common.regions.RegionPreparationRoutedCommandTest.Fixture;
import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import example.foreignmod.ForeignMod;
import io.netty.channel.ChannelFutureListener;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.game.ClientboundChunkBatchFinishedPacket;
import net.minecraft.network.protocol.game.ClientboundChunkBatchStartPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.server.TickTask;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ChunkResult;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.PlayerChunkSender;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.chunk.LevelChunk;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link VanillaChunkSends} with real islands, claims and lanes. The body that the sender mixin takes
 * from vanilla is a recorder here.
 */
@Isolated
final class VanillaChunkSendsTest {

    /** In the player's island, in a second island, and in nobody's. */
    private static final int SIDE = 1 << RegionGrid.DEFAULT_SHIFT;
    private static final ChunkPos HOME = new ChunkPos(1, 1);
    private static final ChunkPos HOME_FAR = new ChunkPos(1, SIDE - 1);
    private static final ChunkPos OTHER = new ChunkPos(3 * SIDE + 1, 1);
    private static final ChunkPos NOBODYS = new ChunkPos(400, 400);

    @BeforeAll
    static void bootstrapMinecraft() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    @Test
    void everySentChunkIsFollowedOnceUnderTheClaimsItNeeds() throws Exception {
        try (World world = new World()) {
            world.sent(OTHER);
            world.sent(NOBODYS);
            world.sent(HOME);
            List<ChunkPos> followed = new ArrayList<>();
            VanillaChunkSends.follow(world.player, world.level, sent -> {
                ChunkPos pos = sent.chunks(1.0F).getFirst().getPos();
                followed.add(pos);
                assertTrue(IslandCommands.mainHolds(world.home), "nothing drops the chunk meanwhile");
                assertTrue(!pos.equals(OTHER) || IslandCommands.mainHolds(world.other));
            });
            assertEquals(List.of(OTHER, NOBODYS, HOME), followed, "in the order of the sends");
            assertFalse(IslandCommands.mainHolds(world.home) || IslandCommands.mainHolds(world.other));
            VanillaChunkSends.follow(world.player, world.level, sent -> followed.add(null));
            assertEquals(3, followed.size());
            assertTrue(world.f.tasks.isEmpty(), "nothing left over");
        }
    }

    @Test
    void aChunkTheClientDoesNotKeepIsNotFollowed() throws Exception {
        try (World world = new World()) {
            world.sent(HOME);
            ChunkDelivery.untrack(world.player, HOME);
            world.sent(HOME_FAR);
            TestPlayer predecessor = world.newPlayer(world.player.connection);
            world.session.pendingChunkSent.add(new VanillaChunkSends.SentChunk(
                    world.session.records.get(HOME_FAR.pack()), world.chunks.get(HOME_FAR.pack()), null, predecessor));
            world.sent(NOBODYS);
            world.chunks.get(NOBODYS.pack()).localLevel = TestUnsafe.allocate(TestLevel.class);
            List<ChunkPos> followed = new ArrayList<>();
            VanillaChunkSends.follow(world.player, world.level, sent -> followed.add(sent.chunks(1.0F).getFirst().getPos()));
            assertEquals(List.of(HOME_FAR), followed, "dropped, sent before a respawn, sent in another level");
            assertTrue(world.session.pendingChunkSent.isEmpty());
        }
    }

    @Test
    void mainComesBackWhenARunningIslandEndsItsTick() throws Exception {
        try (World world = new World()) {
            world.sent(OTHER);
            world.sent(HOME);
            List<ChunkPos> followed = new ArrayList<>();
            Runnable follow = () -> VanillaChunkSends.follow(world.player, world.level,
                    sent -> followed.add(sent.chunks(1.0F).getFirst().getPos()));
            world.other.unitClaim.set(true);
            follow.run();
            assertEquals(List.of(HOME), followed, "Main does not wait for the other island");
            world.sender.onOwed = follow;
            world.runMainTasks();
            assertEquals(List.of(HOME), followed, "still in its tick");
            world.other.unitClaim.set(false);
            assertTrue(RegionScheduler.drainReadyMainTracking());
            assertEquals(List.of(HOME, OTHER), followed);
            assertNull(world.session.owed);
            assertEquals(0L, world.session.owedSinceNanos);
            assertFalse(RegionScheduler.drainReadyMainTracking());
        }
    }

    @Test
    void whatWaitedInOneLevelHasNotWaitedInTheNext() throws Exception {
        try (World world = new World()) {
            world.sent(OTHER);
            world.other.unitClaim.set(true);
            VanillaChunkSends.follow(world.player, world.level, sent -> { });
            assertTrue(world.session.owedSinceNanos != 0L);
            world.player.localLevel = TestUnsafe.allocate(TestLevel.class);
            world.other.unitClaim.set(false);
            world.runMainTasks();
            RegionScheduler.drainReadyMainTracking();
            assertNull(world.session.owed);
            assertEquals(0L, world.session.owedSinceNanos, "the first busy island there would cost a fence of all islands");
            world.player.localLevel = world.level;
        }
    }

    @Test
    void theIslandOfThePlayerIsNeededTooAndAPlayerOfNobodyIsNotAskedForAgain() throws Exception {
        try (World world = new World()) {
            world.sent(NOBODYS);
            int[] followed = {0};
            Runnable follow = () -> VanillaChunkSends.follow(world.player, world.level, sent -> followed[0]++);
            world.home.unitClaim.set(true);
            world.sender.onOwed = follow;
            follow.run();
            assertEquals(0, followed[0], "a turn of the player could drop the chunk");
            assertSame(world.home, world.session.owed.claimOwner());
            world.home.unitClaim.set(false);
            world.runMainTasks();
            assertEquals(1, followed[0]);

            // Disconnecting or on its way to another level: the next send slot looks again.
            world.sent(HOME);
            AsyncIslandPlayerTicks.PlayerState turn = new AsyncIslandPlayerTicks.PlayerState();
            turn.mainDisconnectPending = true;
            world.player.turn = turn;
            follow.run();
            assertEquals(1, followed[0]);
            assertNull(world.session.owed, "Main's idle wait must not spin on it");
            assertEquals(1, world.session.pendingChunkSent.size());
        }
    }

    @Test
    void islandsThatNeverPauseTogetherGetAFence() throws Exception {
        try (World world = new World()) {
            world.sent(OTHER);
            boolean[] fenced = {false};
            Runnable follow = () -> VanillaChunkSends.follow(world.player, world.level,
                    sent -> fenced[0] = world.f.runtime.currentThreadHoldsAllClaims());
            world.sender.onOwed = follow;
            world.other.unitClaim.set(true);
            world.session.owedSinceNanos = System.nanoTime() - 2_000_000_000L;
            follow.run();
            world.other.unitClaim.set(false);
            assertFalse(RegionScheduler.drainReadyMainTracking(), "not through the lane of single islands");
            world.f.pool.drainMainSafeAll(true);
            assertTrue(fenced[0]);
            assertEquals(0L, world.session.owedSinceNanos);
        }
    }

    @Test
    void vanillasBatchTakesTheNearestChunksAndABusyOneKeepsItsPlace() throws Exception {
        try (World world = new World()) {
            for (ChunkPos pos : List.of(NOBODYS, OTHER, HOME_FAR, HOME)) world.tracked(pos);
            List<List<ChunkPos>> batches = new ArrayList<>();
            Runnable send = () -> VanillaChunkSends.sendBatch(world.player, world.level, batch -> {
                assertNull(batch.sentPacket(), "this run sends vanilla's own packets");
                List<LevelChunk> chunks = batch.chunks(3.9F);
                for (LevelChunk chunk : chunks) {
                    ChunkDelivery.Rec record = world.session.records.get(chunk.getPos().pack());
                    assertSame(St.ENQUEUED, record.st);
                    assertTrue(record.clientMayHaveChunk, "a drop from now on needs a Forget");
                }
                batches.add(chunks.stream().map(LevelChunk::getPos).toList());
            });
            world.other.unitClaim.set(true);
            send.run();
            assertEquals(List.of(List.of(HOME, HOME_FAR)), batches, "the far chunk does not jump the queue");
            world.other.unitClaim.set(false);
            world.sender.onOwed = send;
            world.runMainTasks();
            assertEquals(List.of(OTHER, NOBODYS), batches.get(1));

            assertEquals(List.of(2, 2), world.session.outstanding.stream().map(batch -> batch.count).toList());
            ChunkDelivery.onAck(world.player);
            assertSame(St.ACKNOWLEDGED, world.session.records.get(HOME.pack()).st);
            assertSame(St.ENQUEUED, world.session.records.get(OTHER.pack()).st);
            assertFalse(world.session.hasUnsent());
            send.run();
            assertEquals(2, batches.size(), "nothing to send: vanilla's body does not even start");
        }
    }

    @Test
    void unreadyNearestChunkConsumesTheVanillaBatchLimit() throws Exception {
        try (World world = new World()) {
            world.tracked(HOME_FAR);
            world.tracked(HOME);
            TestChunkMap map = (TestChunkMap) world.level.source.chunkMap;
            var dependency = new CompletableFuture<Void>();
            map.holders.get(HOME.pack()).addSendDependency(dependency);
            var packets = new ArrayList<Packet<?>>();
            var connection = new Connection(PacketFlow.SERVERBOUND) {
                @Override
                public void send(Packet<?> packet, ChannelFutureListener listener, boolean flush) {
                    packets.add(packet);
                }
            };
            TestUnsafe.set(ServerCommonPacketListenerImpl.class, world.player.connection, "connection", connection);

            var vanilla = new PlayerChunkSender(false);
            vanilla.markChunkPendingToSend(world.chunks.get(HOME.pack()));
            vanilla.markChunkPendingToSend(world.chunks.get(HOME_FAR.pack()));
            TestUnsafe.set(PlayerChunkSender.class, vanilla, "batchQuota", 1.0F);
            var collect = TestUnsafe.method(PlayerChunkSender.class,
                    "collectChunksToSend", ChunkMap.class, ChunkPos.class);

            for (int pass = 0; pass < 3; pass++) {
                @SuppressWarnings("unchecked")
                List<LevelChunk> expected = (List<LevelChunk>) TestUnsafe.invoke(collect, vanilla, map, HOME);
                sendSelection(world.player.connection, expected);
                var vanillaPackets = List.copyOf(packets);
                packets.clear();

                VanillaChunkSends.sendBatch(world.player, world.level,
                        body -> sendSelection(world.player.connection, body.chunks(1.0F)));
                assertEquals(vanillaPackets, packets, "chunk batch " + pass + " must match vanilla");
                packets.clear();
                dependency.complete(null);
            }
        }
    }

    /** Packet construction is the loader's body; the selector and recipient connection are real. */
    private static void sendSelection(ServerGamePacketListenerImpl listener, List<LevelChunk> chunks) {
        if (chunks.isEmpty()) return;
        listener.send(ClientboundChunkBatchStartPacket.INSTANCE);
        for (LevelChunk chunk : chunks) {
            ChunkPos pos = chunk.getPos();
            listener.send(new ClientboundLevelChunkWithLightPacket(pos.x(), pos.z(), null, null));
        }
        listener.send(new ClientboundChunkBatchFinishedPacket(chunks.size()));
    }

    @Test
    void aFailureOfTheModGoesOutLikeInVanillaAndTheClaimsAreGivenBack() throws Exception {
        try (World world = new World()) {
            world.sent(OTHER);
            IllegalArgumentException failure = ForeignMod.exception("the mod cannot send its data");
            assertSame(failure, assertThrows(IllegalArgumentException.class,
                    () -> VanillaChunkSends.follow(world.player, world.level, sent -> { throw failure; })));
            assertFalse(world.home.unitClaim.get() || world.other.unitClaim.get());
            assertFalse(world.session.inVanillaSend);
        }
    }

    /** Main waiting inside a mod's code serves its lanes, and can come back to the same player. */
    @Test
    void aPassInsideAPassLeavesTheRestToTheOuterOne() throws Exception {
        try (World world = new World()) {
            world.sent(HOME);
            world.sent(NOBODYS);
            List<ChunkPos> followed = new ArrayList<>();
            VanillaChunkSends.follow(world.player, world.level, sent -> {
                followed.add(sent.chunks(1.0F).getFirst().getPos());
                VanillaChunkSends.follow(world.player, world.level, inner -> followed.add(null));
            });
            assertEquals(List.of(HOME, NOBODYS), followed);
        }
    }

    private static final class World implements AutoCloseable {
        final Fixture f = new Fixture(TestLevel.class, 1, new long[]{3L});
        final TestLevel level = (TestLevel) f.level;
        final IslandRegistry.PIsland home = f.island;
        final IslandRegistry.PIsland other = f.extra.getFirst();
        final TestSender sender = new TestSender();
        final TestPlayer player;
        final Map<Long, TestChunk> chunks = new HashMap<>();
        final ChunkDelivery.PlayerState session;

        World() throws Exception {
            f.pool.start();
            TestChunkMap map = TestUnsafe.allocate(TestChunkMap.class);
            map.holders = new HashMap<>();
            level.source = TestUnsafe.allocate(ServerChunkCache.class);
            TestUnsafe.set(ServerChunkCache.class, level.source, "chunkMap", map);
            Long2ObjectOpenHashMap<EpochDomain> cells = new Long2ObjectOpenHashMap<>();
            cells.put(0L, home.domain);
            cells.put(3L, other.domain);
            TestUnsafe.set(RegionizedServer.class, f.runtime, "cellDomainSnapshot", cells);
            assertSame(home, f.runtime.islandOwnerOfChunk(HOME.pack()));
            assertSame(home, f.runtime.islandOwnerOfChunk(HOME_FAR.pack()));
            assertSame(other, f.runtime.islandOwnerOfChunk(OTHER.pack()));
            assertNull(f.runtime.islandOwnerOfChunk(NOBODYS.pack()));

            TestListener listener = TestUnsafe.allocate(TestListener.class);
            TestUnsafe.set(ServerGamePacketListenerImpl.class, listener, "chunkSender", sender);
            player = newPlayer(listener);
            ChunkDelivery.beginTrackingLevel(player, level);
            session = ChunkDelivery.session(player);
        }

        TestPlayer newPlayer(ServerGamePacketListenerImpl listener) throws Exception {
            TestPlayer created = TestUnsafe.allocate(TestPlayer.class);
            created.localLevel = level;
            created.connection = listener;
            TestUnsafe.set(Entity.class, created, "uuid", UUID.randomUUID());
            TestUnsafe.set(Entity.class, created, "chunkPosition", HOME);
            return created;
        }

        ChunkDelivery.Rec tracked(ChunkPos pos) throws Exception {
            TestChunk chunk = TestUnsafe.allocate(TestChunk.class);
            chunk.localLevel = level;
            chunk.position = pos;
            chunks.put(pos.pack(), chunk);
            var holder = new ChunkHolder(pos, 32, LevelHeightAccessor.create(0, 16), null, null, null);
            TestUnsafe.set(ChunkHolder.class, holder, "tickingChunkFuture",
                    CompletableFuture.completedFuture(ChunkResult.of(chunk)));
            ((TestChunkMap) level.source.chunkMap).holders.put(pos.pack(), holder);
            ChunkDelivery.track(player, chunk);
            return session.records.get(pos.pack());
        }

        /** As the publication of a batch leaves it. */
        void sent(ChunkPos pos) throws Exception {
            ChunkDelivery.Rec record = tracked(pos);
            session.pendingChunkSent.add(new VanillaChunkSends.SentChunk(record, chunks.get(pos.pack()), null, player));
        }

        void runMainTasks() {
            for (TickTask task; (task = f.tasks.poll()) != null; ) task.run();
        }

        @Override
        public void close() throws Exception {
            home.unitClaim.set(false);
            other.unitClaim.set(false);
            sender.onOwed = null;
            player.turn = null;
            runMainTasks();
            RegionScheduler.cancelQueuedMainTracking(null);
            ChunkDelivery.quit(player);
            f.close();
        }
    }

    private static final class TestSender extends PlayerChunkSender implements FabroliaSenderPlayer {
        Runnable onOwed;

        TestSender() {
            super(false);
        }

        @Override public void fabrolia$setPlayer(ServerPlayer player) { }
        @Override public ServerPlayer fabrolia$player() { return null; }
        @Override public void fabrolia$enqueueChunkBatchAckBits(int desiredChunksPerTickBits) { }
        @Override public void fabrolia$discardChunkBatchAcks() { }
        @Override public ChunkSendBody fabrolia$sendBody() { return null; }

        @Override
        public void fabrolia$sendOwed(ServerPlayer player) {
            if (onOwed != null) onOwed.run();
        }
    }

    private static final class TestLevel extends ServerLevel {
        ServerChunkCache source;

        private TestLevel() { super(null, null, null, null, null, null, null, false); }
        @Override public ServerChunkCache getChunkSource() { return source; }
    }

    private static final class TestChunkMap extends ChunkMap {
        Map<Long, ChunkHolder> holders;

        private TestChunkMap() {
            super(null, null, null, null, null, null, null, null, null, null, 0, false);
        }
        @Override public LevelChunk getChunkToSend(long key) {
            ChunkHolder holder = holders.get(key);
            return holder == null ? null : holder.getChunkToSend();
        }
    }

    private static final class TestChunk extends LevelChunk {
        ServerLevel localLevel;
        ChunkPos position;

        private TestChunk() { super(null, new ChunkPos(0, 0)); }
        @Override public Level getLevel() { return localLevel; }
        @Override public ChunkPos getPos() { return position; }
    }

    private static final class TestListener extends ServerGamePacketListenerImpl implements FabroliaDeliveryListener {
        boolean retired;

        private TestListener() { super(null, null, null, null); }
        @Override public void fabrolia$markDeliveryRetired() { retired = true; }
        @Override public boolean fabrolia$deliveryRetired() { return retired; }
    }

    private static final class TestPlayer extends ServerPlayer implements AsyncIslandPlayerAccess {
        ServerLevel localLevel;
        AsyncIslandPlayerTicks.PlayerState turn;

        private TestPlayer() { super(null, null, null, null); }
        @Override public ServerLevel level() { return localLevel; }
        @Override public boolean isAlive() { return true; }
        @Override public AsyncIslandPlayerTicks.PlayerState fabrolia$asyncIslandPlayerState() { return turn; }
    }
}
