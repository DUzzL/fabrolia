package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.mixin.server.ChunkMapTrackedEntityMixin;
import com.axalotl.fabrolia.common.mixin.server.ServerEntityIslandTrackingMixin;
import com.google.common.collect.ImmutableList;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.netty.channel.ChannelFutureListener;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerEntity;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.util.debug.LevelDebugSynchronizers;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.*;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Transformed tracker entry points, vanilla ServerEntity pairing packets, and a recording connection. */
final class TrackingPacketFixture implements AutoCloseable {
    record Sent(String action, Connection recipient, int entityId) {}

    static final int ENTITY_ID = 52;

    final RegionPreparationRoutedCommandTest.Fixture world =
            new RegionPreparationRoutedCommandTest.Fixture(ServerLevel.class, 1, new long[]{3L});
    final ServerLevel level = world.level;
    final Frame frame = allocate(Frame.class);
    final Tracker tracker;
    final List<Sent> wire = new ArrayList<>();

    TrackingPacketFixture() throws Exception {
        world.runtime.asyncActive = false;
        set(ServerLevel.class, level, "debugSynchronizers", new LevelDebugSynchronizers(level));
        set(RegionizedServer.class, world.runtime, "trackingTopologyAdmission", new TrackingTopologyAdmissionGate());
        var domains = new Long2ObjectOpenHashMap<EpochDomain>();
        domains.put(0L, world.island.domain);
        domains.put(3L, world.extra.getFirst().domain);
        set(RegionizedServer.class, world.runtime, "cellDomainSnapshot", domains);
        set(Entity.class, frame, "level", level);
        set(Entity.class, frame, "type", EntityTypes.ITEM_FRAME);
        set(Entity.class, frame, "passengers", ImmutableList.of());
        set(Entity.class, frame, "chunkPosition", new ChunkPos(0, 0));
        frame.setId(ENTITY_ID);
        frame.lease = new EntityTickLease();
        tracker = new Tracker(frame);
        world.pool.start();
    }

    Viewer viewer() throws Exception {
        var connection = new Connection(PacketFlow.SERVERBOUND) {
            @Override
            public void send(Packet<?> packet, ChannelFutureListener listener, boolean flush) {
                if (packet instanceof ClientboundRemoveEntitiesPacket remove) {
                    for (int id : remove.entityIds()) wire.add(new Sent("remove", this, id));
                } else if (packet instanceof ClientboundSetEntityMotionPacket motion) {
                    wire.add(new Sent("motion", this, motion.id()));
                } else {
                    var bundle = assertInstanceOf(ClientboundBundlePacket.class, packet);
                    for (var part : bundle.subPackets()) {
                        var add = assertInstanceOf(ClientboundAddEntityPacket.class, part);
                        wire.add(new Sent("spawn", this, add.getId()));
                    }
                }
            }
        };
        var player = allocate(Viewer.class);
        player.setId(7);
        set(Entity.class, player, "level", level);
        set(Entity.class, player, "passengers", ImmutableList.of());
        player.lease = new EntityTickLease();
        player.connection = allocate(ServerGamePacketListenerImpl.class);
        player.connection.player = player;
        set(ServerCommonPacketListenerImpl.class, player.connection, "connection", connection);
        return player;
    }

    void flushPairings() {
        assertTrue(IslandCommands.tryMainClaim(world.island, "tracking test"));
        try {
            IslandEntityTracking.pairAtOnce(tracker);
        } finally {
            IslandCommands.mainRelease(world.island);
        }
    }

    void enableCadence() throws Exception {
        enableCadence(level);
    }

    static TickingDistance enableCadence(ServerLevel level) throws Exception {
        var source = allocate(ServerChunkCache.class);
        var map = allocate(TickingChunkMap.class);
        map.distance = allocate(TickingDistance.class);
        set(ServerChunkCache.class, source, "chunkMap", map);
        set(ServerLevel.class, level, "chunkSource", source);
        return map.distance;
    }

    void ownerTrackingPass(IslandRegistry.PIsland island) {
        assertTrue(IslandCommands.tryMainClaim(island, "tracking test"));
        try {
            IslandEntityTracking.flush(world.runtime, island);
        } finally {
            IslandCommands.mainRelease(island);
        }
    }

    void mainTrackingPass() throws Exception {
        var publisher = new ServerEntityIslandTrackingMixin() {};
        set(ServerEntityIslandTrackingMixin.class, publisher, "entity", frame);
        publisher.fabrolia$bindTracker(tracker);
        invoke(method(ServerEntityIslandTrackingMixin.class, "fabrolia$routeAutonomousEntityPublication",
                Operation.class), publisher, (Operation<Void>) ignored -> null);
    }

    private static final class TickingChunkMap extends ChunkMap {
        TickingDistance distance;
        private TickingChunkMap() { super(null, null, null, null, null, null, null, null, null, null, 0, false); }
        @Override public net.minecraft.server.level.DistanceManager getDistanceManager() { return distance; }
    }

    static final class TickingDistance extends DistanceManager {
        boolean onlyLoaded;
        private TickingDistance() { super(null, Runnable::run, Runnable::run); }
        @Override public boolean inEntityTickingRange(long key) { return !onlyLoaded; }
        @Override protected boolean isChunkToRemove(long key) { throw new AssertionError(); }
        @Override protected ChunkHolder getChunk(long key) { throw new AssertionError(); }
        @Override protected ChunkHolder updateChunkScheduling(long key, int level, ChunkHolder chunk, int oldLevel) {
            throw new AssertionError();
        }
    }

    @Override
    public void close() throws Exception {
        try {
            IslandEntityTracking.retire(tracker);
            RegionScheduler.cancelQueuedMainTracking(null);
        } finally {
            world.close();
        }
    }

    static Sent packet(String action, ServerPlayer viewer) throws ReflectiveOperationException {
        return new Sent(action, (Connection) get(ServerCommonPacketListenerImpl.class,
                viewer.connection, "connection"), ENTITY_ID);
    }

    static final class Viewer extends ServerPlayer implements ParallelProcessor.TickGuard {
        EntityTickLease lease;
        private Viewer() { super(null, null, null, null); }
        @Override public boolean hasDisconnected() { return false; }
        @Override public EntityTickLease fabrolia$tickLease() { return lease; }
        @Override public byte fabrolia$getSyncCache() { return 0; }
        @Override public void fabrolia$setSyncCache(byte value) {}
    }

    static final class Frame extends ItemFrame implements ParallelProcessor.TickGuard {
        Consumer<ServerPlayer> onSeen;
        Consumer<ServerPlayer> onUnseen;
        EntityTickLease lease;
        private Frame() { super(null, null); }
        @Override public EntityTickLease fabrolia$tickLease() { return lease; }
        @Override public byte fabrolia$getSyncCache() { return 0; }
        @Override public void fabrolia$setSyncCache(byte value) {}

        @Override
        public Packet<ClientGamePacketListener> getAddEntityPacket(ServerEntity publisher) {
            return new ClientboundAddEntityPacket(getId(), new UUID(0, 52), 0, 64, 0, 0, 0,
                    EntityTypes.ITEM_FRAME, 0, Vec3.ZERO, 0);
        }

        @Override public void startSeenByPlayer(ServerPlayer viewer) {
            if (onSeen != null) onSeen.accept(viewer);
        }

        @Override public void stopSeenByPlayer(ServerPlayer viewer) {
            if (onUnseen != null) onUnseen.accept(viewer);
        }
    }

    static final class Tracker extends ChunkMapTrackedEntityMixin {
        final ServerEntity vanilla;
        final Set<ServerGamePacketListenerImpl> viewers;
        int declineRemovals;
        boolean declineOwnerRemoval;
        Runnable publishState;

        @SuppressWarnings("unchecked")
        Tracker(Frame frame) throws Exception {
            entity = frame;
            vanilla = TestServerEntity.installIn(this);
            set(ServerEntity.class, vanilla, "entity", frame);
            viewers = (Set<ServerGamePacketListenerImpl>) get(ChunkMapTrackedEntityMixin.class, this, "seenBy");
            invoke(method(ChunkMapTrackedEntityMixin.class, "fabrolia$initializeIslandTrackingState", CallbackInfo.class),
                    this, new CallbackInfo("<init>", false));
        }

        @Override public void updatePlayer(ServerPlayer player) {
            wrap("updatePlayer", ServerPlayer.class, player, args -> {
                var viewer = (ServerPlayer) args[0];
                if (viewers.add(viewer.connection)) vanilla.addPairing(viewer);
                return null;
            });
        }

        @Override public void updatePlayers(List<ServerPlayer> players) {
            wrap("fabrolia$stageBulkUpdatePlayers", List.class, players, args -> {
                for (Object viewer : (List<?>) args[0]) updatePlayer((ServerPlayer) viewer);
                return null;
            });
        }

        @Override public void removePlayer(ServerPlayer player) {
            wrap("fabrolia$removePlayer", ServerPlayer.class, player, args -> {
                // A mixin may decline the vanilla body's removal without throwing.
                if (declineOwnerRemoval && IslandEntityTracking.isRemovalCommit(this, player)) {
                    declineOwnerRemoval = false;
                } else if (declineRemovals > 0) {
                    declineRemovals--;
                } else {
                    var viewer = (ServerPlayer) args[0];
                    if (viewers.remove(viewer.connection)) vanilla.removePairing(viewer);
                }
                return null;
            });
        }

        void retire() {
            try {
                invoke(method(ChunkMapTrackedEntityMixin.class, "fabrolia$broadcastRemoved", Operation.class),
                        this, (Operation<Void>) args -> {
                            for (var viewer : viewers) vanilla.removePairing(viewer.player);
                            return null;
                        });
            } catch (Exception failure) {
                throw new AssertionError(failure);
            }
        }
        @Override
        public synchronized boolean fabrolia$sendIslandChanges() {
            if (publishState != null) publishState.run();
            fabrolia$markIslandTrackingPublished();
            return true;
        }

        private void wrap(String name, Class<?> type, Object input, Operation<Void> original) {
            try {
                invoke(method(ChunkMapTrackedEntityMixin.class, name, type, Operation.class), this, input, original);
            } catch (Exception failure) {
                throw new AssertionError(failure);
            }
        }
    }
}
