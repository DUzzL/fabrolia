package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.mixin.server.ChunkMapTrackedEntityMixin;
import com.axalotl.fabrolia.common.mixin.server.ServerEntityIslandTrackingMixin;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.server.level.ServerEntity;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.util.List;
import java.util.Set;

import static com.axalotl.fabrolia.common.regions.TrackingPacketFixture.packet;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.*;
import static org.junit.jupiter.api.Assertions.*;

@Isolated
class TrackerDeliveryPacketsTest {
    @BeforeAll
    static void bootstrap() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    @Test
    void decoratedTransportCannotReviveARetiredPublisher() throws Exception {
        try (var f = new TrackingPacketFixture()) {
            var viewer = f.viewer();
            f.tracker.updatePlayer(viewer);
            var publisher = new ServerEntityIslandTrackingMixin() {};
            var transport = (ServerEntity.Synchronizer) java.lang.reflect.Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[]{ServerEntity.Synchronizer.class},
                    (proxy, method, args) -> {
                        viewer.connection.send((Packet<?>) args[0]);
                        return null;
                    });
            set(ServerEntityIslandTrackingMixin.class, publisher, "entity", f.frame);
            set(ServerEntityIslandTrackingMixin.class, publisher, "synchronizer", transport);
            publisher.fabrolia$bindTracker(f.tracker);
            var sendChanges = method(ServerEntityIslandTrackingMixin.class,
                    "fabrolia$routeAutonomousEntityPublication", Operation.class);
            var motion = new ClientboundSetEntityMotionPacket(f.frame.getId(), Vec3.ZERO);
            Operation<Void> sendState = args -> {
                transport.sendToTrackingPlayers(motion);
                return null;
            };
            invoke(sendChanges, publisher, sendState);
            assertEquals(List.of(packet("spawn", viewer), packet("motion", viewer)), f.wire);

            invoke(method(ChunkMapTrackedEntityMixin.class,
                            "fabrolia$broadcastRemoved", Operation.class), f.tracker,
                    (Operation<Void>) args -> {
                        f.tracker.vanilla.removePairing(viewer);
                        return null;
                    });
            invoke(sendChanges, publisher, sendState);
            assertEquals(List.of(packet("spawn", viewer), packet("motion", viewer), packet("remove", viewer)),
                    f.wire, "the decorated publisher cannot send another state packet after retirement");
        }
    }

    @Test
    void postPairingRegistrationFollowsTheEntityAfterItsCallbackMovesIt() throws Exception {
        try (var f = new TrackingPacketFixture()) {
            var first = f.viewer();
            var second = f.viewer();
            f.enableCadence();
            var destination = f.world.extra.getFirst();
            var destinationChunk = new ChunkPos(3 << RegionGrid.DEFAULT_SHIFT, 0);
            f.frame.onSeen = viewer -> {
                if (viewer == second) setUnchecked(Entity.class, f.frame, "chunkPosition", destinationChunk);
            };
            f.tracker.publishState = () -> {
                var motion = new ClientboundSetEntityMotionPacket(f.frame.getId(), Vec3.ZERO);
                for (var viewer : f.tracker.viewers) viewer.send(motion);
            };

            f.world.runtime.asyncActive = true;
            f.tracker.updatePlayer(first);
            f.tracker.updatePlayer(second);
            f.ownerTrackingPass(f.world.island);
            assertEquals(List.of(packet("spawn", first), packet("spawn", second)), f.wire);
            f.wire.clear();

            f.ownerTrackingPass(f.world.island);
            assertEquals(List.of(), f.wire, "the old island cannot publish after the callback moves the entity");
            f.ownerTrackingPass(destination);
            assertEquals(Set.of(packet("motion", first), packet("motion", second)), Set.copyOf(f.wire),
                    "both connections receive the next state publication from the destination island");
            assertEquals(2, f.wire.size());
        }
    }

}
