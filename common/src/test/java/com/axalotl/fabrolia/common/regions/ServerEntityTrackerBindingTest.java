package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.mixin.server.ChunkMapTrackedEntityMixin;
import com.axalotl.fabrolia.common.mixin.server.ServerEntityIslandTrackingMixin;
import com.google.common.collect.ImmutableList;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.server.level.ServerEntity;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.decoration.ItemFrame;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;
import java.util.function.Predicate;

import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.allocate;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.invoke;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.set;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A mod may wrap the synchronizer a tracker hands to its ServerEntity; the tracker still rules the publication. */
class ServerEntityTrackerBindingTest {

    @BeforeAll
    static void bootstrap() {
        TickDomainsProductionPathTest.bootstrapMinecraft();
    }

    @Test
    void theTrackerBindsItselfBeforeItIsRegistered() throws Exception {
        Tracker tracker = new Tracker(frame());
        assertSame(tracker, tracker.serverEntity.tracker);
    }

    @Test
    void aWrappedSynchronizerPublishesUnderTheTrackersMonitor() throws Exception {
        Entity entity = frame();
        Tracker tracker = new Tracker(entity);
        Wrapper wrapper = new Wrapper();
        Publication publication = new Publication(entity, wrapper);
        publication.fabrolia$bindTracker(tracker);

        long before = tracker.fabrolia$islandTrackingPublicationGeneration();
        int[] sent = {0};
        publication.sendChanges(() -> {
            sent[0]++;
            assertTrue(Thread.holdsLock(tracker), "pairing and publication share the tracker's monitor");
            assertFalse(Thread.holdsLock(wrapper));
        });
        assertEquals(1, sent[0]);
        assertEquals(before + 1, tracker.fabrolia$islandTrackingPublicationGeneration(),
                "an island publication is proven by the generation of its tracker");
    }

    @Test
    void aRetiredTrackerBehindAWrappedSynchronizerSendsNothing() throws Exception {
        Entity entity = frame();
        Tracker tracker = new Tracker(entity);
        Publication publication = new Publication(entity, new Wrapper());
        publication.fabrolia$bindTracker(tracker);
        tracker.fabrolia$deactivateIslandTracking();

        publication.sendChanges(() -> { throw new AssertionError("a dead tracker published"); });
        assertEquals(0L, tracker.fabrolia$islandTrackingPublicationGeneration());
    }

    @Test
    void aServerEntityWithoutATrackerKeepsVanillasSynchronizer() throws Exception {
        Wrapper own = new Wrapper();
        Publication publication = new Publication(frame(), own);
        assertSame(own, publication.fabrolia$tracker());
        int[] sent = {0};
        publication.sendChanges(() -> {
            sent[0]++;
            assertTrue(Thread.holdsLock(own));
        });
        assertEquals(1, sent[0]);
    }

    private static Entity frame() throws Exception {
        Frame frame = allocate(Frame.class);
        set(Entity.class, frame, "passengers", ImmutableList.of());
        return frame;
    }

    private static final class Frame extends ItemFrame implements ParallelProcessor.TickGuard {
        private final EntityTickLease lease = new EntityTickLease();
        private Frame() { super(null, null); }
        @Override public EntityTickLease fabrolia$tickLease() { return lease; }
        @Override public byte fabrolia$getSyncCache() { return 0; }
        @Override public void fabrolia$setSyncCache(byte value) {}
    }

    /** What Polymer puts in front of every tracker. */
    private static final class Wrapper implements ServerEntity.Synchronizer {
        @Override public void sendToTrackingPlayers(Packet<? super ClientGamePacketListener> packet) {}
        @Override public void sendToTrackingPlayersAndSelf(Packet<? super ClientGamePacketListener> packet) {}
        @Override public void sendToTrackingPlayersFiltered(
                Packet<? super ClientGamePacketListener> packet, Predicate<ServerPlayer> targets) {}
    }

    private static final class Publication extends ServerEntityIslandTrackingMixin {
        Publication(Entity entity, ServerEntity.Synchronizer synchronizer) throws Exception {
            set(ServerEntityIslandTrackingMixin.class, this, "entity", entity);
            set(ServerEntityIslandTrackingMixin.class, this, "synchronizer", synchronizer);
        }

        void sendChanges(Runnable body) throws Exception {
            invoke(ServerEntityIslandTrackingMixin.class.getDeclaredMethod(
                    "fabrolia$routeAutonomousEntityPublication", Operation.class), this,
                    (Operation<Void>) args -> {
                        body.run();
                        return null;
                    });
        }
    }

    private static final class Tracker extends ChunkMapTrackedEntityMixin {
        final TestServerEntity serverEntity;

        Tracker(Entity entity) throws Exception {
            this.entity = entity;
            this.serverEntity = TestServerEntity.installIn(this);
            invoke(ChunkMapTrackedEntityMixin.class.getDeclaredMethod(
                    "fabrolia$initializeIslandTrackingState", CallbackInfo.class), this,
                    new CallbackInfo("<init>", false));
        }

        @Override public void updatePlayer(ServerPlayer player) { throw new AssertionError(); }
        @Override public void updatePlayers(List<ServerPlayer> players) { throw new AssertionError(); }
        @Override public void removePlayer(ServerPlayer player) { throw new AssertionError(); }
    }
}
