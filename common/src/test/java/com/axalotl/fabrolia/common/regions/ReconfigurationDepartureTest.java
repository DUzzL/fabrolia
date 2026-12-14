package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.mixin.server.ChunkMapTrackedEntityMixin;
import com.google.common.collect.ImmutableList;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.decoration.ItemFrame;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A player's departure into the configuration phase ({@code switchToConfig}) is one step on
 * physical Main, as in vanilla: every game packet of the departure, the trackers'
 * {@code remove_entities} included, is issued before {@code StartConfiguration} and the
 * protocol switch. A removal that waits for a later publication reaches the wire after the
 * switch, where the configuration encoder rejects it and the connection closes.
 */
@Isolated
class ReconfigurationDepartureTest {

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    /**
     * Invariant: inside the leaving viewer's own reconfiguration body, the transformed
     * {@code removePlayer} runs the vanilla removal at once, ahead of whatever the body issues
     * next ({@code StartConfiguration}), and leaves no staged record of that viewer, even where
     * the removal is otherwise staged for a later publication (here: the tracked entity's
     * arrival is pending). Another viewer is not touched.
     */
    @Test
    void leavingViewersRemovalCommitsAtOnceInsideItsReconfiguration() throws Exception {
        try (Fixture f = new Fixture()) {
            GuardedPlayer leaving = f.player();
            GuardedPlayer other = f.player();
            f.tracker.viewers().add(leaving.connection);
            f.tracker.viewers().add(other.connection);
            List<String> issued = new ArrayList<>();
            f.entity.lease.setArrivalPending(true);
            try {
                ReconfigurationDeparture.run(f.server, leaving.connection, () -> {
                    removeThroughTransformedBody(f.tracker, leaving, issued);
                    issued.add("start_configuration");
                });
            } finally {
                f.entity.lease.setArrivalPending(false);
            }
            assertEquals(List.of("remove_entities", "start_configuration"), issued,
                    "the leaving viewer's removal is issued before StartConfiguration");
            assertEquals(0, f.server.getPendingTasksCount(), "no later publication was scheduled");
            assertFalse(f.tracker.viewers().contains(leaving.connection));
            assertFalse(f.tracker.fabrolia$hasPendingIslandPairings(),
                    "nothing of the leaving viewer is left for a later publication");
            assertTrue(f.tracker.viewers().contains(other.connection), "another viewer stays paired");
        }
    }

    /**
     * Invariant: a removal of the leaving viewer staged before its reconfiguration (a dimension
     * change leaves it on the old level's trackers, which the body's removeEntity never visits) is
     * issued before StartConfiguration, not by a later island tail after the protocol switch.
     */
    @Test
    void removalStagedBeforeTheDepartureIsIssuedBeforeStartConfiguration() throws Exception {
        try (Fixture f = new Fixture()) {
            GuardedPlayer leaving = f.player();
            f.tracker.viewers().add(leaving.connection);
            List<String> issued = new ArrayList<>();
            f.tracker.issued = issued;
            f.entity.lease.setArrivalPending(true);
            try {
                assertTrue(IslandEntityTracking.stageRemovalIfOwned(f.tracker, leaving),
                        "before the departure the removal is staged");
            } finally {
                f.entity.lease.setArrivalPending(false);
            }
            assertTrue(issued.isEmpty() && f.tracker.fabrolia$hasPendingIslandPairings());
            ReconfigurationDeparture.run(f.server, leaving.connection,
                    () -> issued.add("start_configuration"), server -> List.of(f.tracker));
            assertEquals(List.of("remove_entities", "start_configuration"), issued,
                    "the staged removal is issued ahead of StartConfiguration");
            assertFalse(f.tracker.fabrolia$hasPendingIslandPairings(), "nothing is left for a later tail");
            assertFalse(f.tracker.viewers().contains(leaving.connection));
        }
    }

    /** A staged, never shown add of the leaving viewer is dropped: no spawn, so no removal either. */
    @Test
    void addStagedBeforeTheDepartureIsDropped() throws Exception {
        try (Fixture f = new Fixture()) {
            GuardedPlayer leaving = f.player();
            List<String> issued = new ArrayList<>();
            f.tracker.issued = issued;
            assertTrue(f.tracker.fabrolia$queueIslandPairing(leaving));
            ReconfigurationDeparture.run(f.server, leaving.connection,
                    () -> issued.add("start_configuration"), server -> List.of(f.tracker));
            assertEquals(List.of("start_configuration"), issued);
            assertFalse(f.tracker.fabrolia$hasPendingIslandPairings());
            assertFalse(f.tracker.viewers().contains(leaving.connection), "the add never commits");
        }
    }

    /** Control: outside the leaving viewer's reconfiguration the same removal is staged. */
    @Test
    void outsideItsReconfigurationTheSameRemovalIsStaged() throws Exception {
        try (Fixture f = new Fixture()) {
            GuardedPlayer viewer = f.player();
            f.tracker.viewers().add(viewer.connection);
            f.entity.lease.setArrivalPending(true);
            try {
                assertTrue(IslandEntityTracking.stageRemovalIfOwned(f.tracker, viewer),
                        "a pending arrival stages the removal");
                assertTrue(f.tracker.fabrolia$hasPendingIslandPairings());
                assertTrue(f.server.getPendingTasksCount() > 0, "its publication waits on Main");
                f.tracker.fabrolia$cancelIslandPairing(viewer);
                // Another player's reconfiguration does not change this viewer's removal.
                GuardedPlayer leaving = f.player();
                ReconfigurationDeparture.run(f.server, leaving.connection, () -> assertTrue(
                        IslandEntityTracking.stageRemovalIfOwned(f.tracker, viewer)));
            } finally {
                f.entity.lease.setArrivalPending(false);
            }
        }
    }

    @Test
    void scopeHoldsOnlyForTheLeavingViewerAndOnlyDuringItsBody() throws Exception {
        try (Fixture f = new Fixture()) {
            GuardedPlayer leaving = f.player();
            GuardedPlayer other = f.player();
            AtomicBoolean ran = new AtomicBoolean();
            ReconfigurationDeparture.run(f.server, leaving.connection, () -> {
                assertTrue(ReconfigurationDeparture.commitsRemovalNow(leaving));
                assertFalse(ReconfigurationDeparture.commitsRemovalNow(other));
                assertFalse(ReconfigurationDeparture.commitsRemovalNow(null));
                ran.set(true);
            });
            assertTrue(ran.get());
            assertFalse(ReconfigurationDeparture.commitsRemovalNow(leaving), "the scope ends with the body");

            RuntimeException thrown = new IllegalStateException("body failed");
            Throwable seen = assertThrows(Throwable.class,
                    () -> ReconfigurationDeparture.run(f.server, leaving.connection, () -> { throw thrown; }));
            assertSame(thrown, seen, "the body's own failure propagates");
            field(RegionScheduler.class, "orphanFatalFailure").set(null, null);
            assertFalse(ReconfigurationDeparture.commitsRemovalNow(leaving), "a failed body ends the scope too");
        }
    }

    @Test
    void offMainOrNestedReconfigurationFailsLoudWithoutRunningTheBody() throws Exception {
        try (Fixture f = new Fixture()) {
            GuardedPlayer leaving = f.player();
            AtomicBoolean ran = new AtomicBoolean();
            field(MinecraftServer.class, "serverThread").set(f.server, new Thread(() -> { }));
            assertThrows(IllegalStateException.class,
                    () -> ReconfigurationDeparture.run(f.server, leaving.connection, () -> ran.set(true)));
            assertFalse(ran.get(), "off physical Main the body does not run");
            field(RegionScheduler.class, "orphanFatalFailure").set(null, null);

            field(MinecraftServer.class, "serverThread").set(f.server, Thread.currentThread());
            AtomicBoolean nestedRan = new AtomicBoolean();
            GuardedPlayer second = f.player();
            assertThrows(IllegalStateException.class, () -> ReconfigurationDeparture.run(f.server, leaving.connection,
                    () -> ReconfigurationDeparture.run(f.server, second.connection, () -> nestedRan.set(true))));
            assertFalse(nestedRan.get(), "a nested reconfiguration body does not run");
            field(RegionScheduler.class, "orphanFatalFailure").set(null, null);
        }
    }

    /** The mixins are not applied in unit tests: pin that both seams are installed. */
    @Test
    void switchToConfigAndTheProtocolSwitchUseTheOrderedSeams() throws Exception {
        String listener = source("mixin/server/ServerGamePacketListenerIslandMixin.java");
        int wrap = listener.indexOf("@WrapMethod(method = \"switchToConfig()V\", require = 1, allow = 1)");
        assertTrue(wrap >= 0, "switchToConfig is wrapped as a whole");
        assertTrue(listener.indexOf("ReconfigurationDeparture.run(", wrap) > wrap,
                "the wrapper runs the vanilla body inside the departure scope");

        String connection = source("mixin/network/ConnectionIslandPlayerMixin.java");
        int sw = connection.indexOf("@WrapOperation(method = {\"setupInboundProtocol\", \"setupOutboundProtocol\"}");
        assertTrue(sw >= 0, "the protocol-switch write is wrapped in both setup methods");
        int body = connection.indexOf("fabrolia$orderedProtocolSwitch", sw);
        assertTrue(body > sw && connection.indexOf("offerChannelOperation", body) > body,
                "off the loop the switch task enters the outbox FIFO");
        assertFalse(connection.contains("fabrolia$publishBeforeProtocolSwitch"),
                "no drain posted ahead of an asynchronous switch");

        String departure = source("regions/ReconfigurationDeparture.java");
        int defer = departure.indexOf("NetherPortalPlayerAccess.deferReconfiguration(listener, () -> run(server, listener, body, trackers))");
        int fence = departure.indexOf("IslandCommands.quiesceAllExcept(null)");
        assertTrue(defer > 0 && defer < fence,
                "a player in an entered Nether transfer is deferred before anything is taken or written");

        String tracking = source("regions/IslandEntityTracking.java");
        int stage = tracking.indexOf("public static boolean stageRemovalIfOwned(");
        int check = tracking.indexOf("ReconfigurationDeparture.commitsRemovalNow(viewer)", stage);
        int queue = tracking.indexOf("fabrolia$queueIslandRemoval(viewer)", stage);
        assertTrue(stage >= 0 && check > stage && check < queue,
                "the departure check precedes every staging decision");
    }

    private static void removeThroughTransformedBody(Tracker tracker, ServerPlayer player,
                                                     List<String> issued) {
        Operation<Void> vanilla = args -> {
            // Vanilla removePlayer: seenBy.remove, then removePairing sends remove_entities.
            if (tracker.viewers().remove(player.connection)) issued.add("remove_entities");
            return null;
        };
        try {
            invoke(ChunkMapTrackedEntityMixin.class.getDeclaredMethod(
                    "fabrolia$removePlayer", ServerPlayer.class, Operation.class), tracker, player, vanilla);
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    private static String source(String relative) throws Exception {
        return Files.readString(Path.of("src/main/java/com/axalotl/fabrolia/common/" + relative));
    }

    private static final class GuardedFrame extends ItemFrame implements ParallelProcessor.TickGuard {
        EntityTickLease lease;
        private GuardedFrame() { super(null, null); }
        @Override public EntityTickLease fabrolia$tickLease() { return lease; }
        @Override public byte fabrolia$getSyncCache() { return 0; }
        @Override public void fabrolia$setSyncCache(byte value) {}
    }

    private static final class GuardedPlayer extends ServerPlayer implements ParallelProcessor.TickGuard {
        EntityTickLease lease;
        private GuardedPlayer() { super(null, null, null, null); }
        @Override public boolean hasDisconnected() { return false; }
        @Override public EntityTickLease fabrolia$tickLease() { return lease; }
        @Override public byte fabrolia$getSyncCache() { return 0; }
        @Override public void fabrolia$setSyncCache(byte value) {}
    }

    /** The mixin's own staging and wrapper code over a recording tracker. */
    private static final class Tracker extends ChunkMapTrackedEntityMixin {
        Tracker(Entity entity) throws Exception {
            this.entity = entity;
            invoke(ChunkMapTrackedEntityMixin.class.getDeclaredMethod(
                    "fabrolia$initializeIslandTrackingState", CallbackInfo.class), this,
                    new CallbackInfo("<init>", false));
        }

        @Override public void updatePlayer(ServerPlayer player) {
            viewers().add(player.connection);
        }

        @Override public void updatePlayers(List<ServerPlayer> players) {
            for (ServerPlayer player : players) updatePlayer(player);
        }

        /** Records the vanilla removal's remove_entities, when a test wants the order. */
        List<String> issued;

        @Override public void removePlayer(ServerPlayer player) {
            if (viewers().remove(player.connection) && issued != null) issued.add("remove_entities");
        }

        @SuppressWarnings("unchecked")
        Set<ServerGamePacketListenerImpl> viewers() {
            try {
                return (Set<ServerGamePacketListenerImpl>) field(
                        ChunkMapTrackedEntityMixin.class, "seenBy").get(this);
            } catch (ReflectiveOperationException failure) {
                throw new AssertionError(failure);
            }
        }

        void retire() throws Exception {
            invoke(ChunkMapTrackedEntityMixin.class.getDeclaredMethod(
                    "fabrolia$broadcastRemoved", Operation.class), this,
                    (Operation<Void>) ignored -> null);
        }
    }

    private static final class Fixture implements AutoCloseable {
        final sun.misc.Unsafe unsafe = (sun.misc.Unsafe) field(sun.misc.Unsafe.class, "theUnsafe").get(null);
        final Object priorPool = field(RegionScheduler.class, "pool").get(null);
        final Object priorTransitionPool = field(RegionScheduler.class, "transitionPool").get(null);
        final Object priorActive = field(RegionScheduler.class, "active").get(null);
        final Object priorServer = field(RegionScheduler.class, "server").get(null);
        final Object priorFailure = field(RegionScheduler.class, "orphanFatalFailure").get(null);
        final MinecraftServer server = (MinecraftServer) unsafe.allocateInstance(TestDedicatedServer.class);
        final ServerLevel level = (ServerLevel) unsafe.allocateInstance(ServerLevel.class);
        final GuardedFrame entity;
        final Tracker tracker;

        Fixture() throws Exception {
            field(MinecraftServer.class, "serverThread").set(server, Thread.currentThread());
            field(MinecraftServer.class, "levels").set(server, Map.of());
            // A staged removal schedules its Main publication here; the tests only count it.
            field(net.minecraft.util.thread.BlockableEventLoop.class, "pendingRunnables")
                    .set(server, new java.util.concurrent.ConcurrentLinkedQueue<>());
            field(ServerLevel.class, "server").set(level, server);
            entity = (GuardedFrame) unsafe.allocateInstance(GuardedFrame.class);
            field(Entity.class, "level").set(entity, level);
            field(Entity.class, "passengers").set(entity, ImmutableList.of());
            entity.lease = new EntityTickLease();
            tracker = new Tracker(entity);
            field(RegionScheduler.class, "pool").set(null, null);
            field(RegionScheduler.class, "transitionPool").set(null, null);
            field(RegionScheduler.class, "active").set(null, false);
            field(RegionScheduler.class, "server").set(null, server);
            field(RegionScheduler.class, "orphanFatalFailure").set(null, null);
        }

        GuardedPlayer player() throws Exception {
            GuardedPlayer player = (GuardedPlayer) unsafe.allocateInstance(GuardedPlayer.class);
            field(Entity.class, "level").set(player, level);
            field(Entity.class, "passengers").set(player, ImmutableList.of());
            player.lease = new EntityTickLease();
            var listener = (ServerGamePacketListenerImpl) unsafe.allocateInstance(ServerGamePacketListenerImpl.class);
            listener.player = player;
            player.connection = listener;
            return player;
        }

        @Override public void close() throws Exception {
            try {
                entity.lease.setArrivalPending(false);
                tracker.retire();
            } finally {
                field(RegionScheduler.class, "pool").set(null, priorPool);
                field(RegionScheduler.class, "transitionPool").set(null, priorTransitionPool);
                field(RegionScheduler.class, "active").set(null, priorActive);
                field(RegionScheduler.class, "server").set(null, priorServer);
                field(RegionScheduler.class, "orphanFatalFailure").set(null, priorFailure);
            }
        }
    }

    private static Object invoke(Method method, Object target, Object... args) throws Exception {
        method.setAccessible(true);
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException wrapper) {
            if (wrapper.getCause() instanceof Exception failure) throw failure;
            if (wrapper.getCause() instanceof Error failure) throw failure;
            throw new AssertionError(wrapper.getCause());
        }
    }

    private static Field field(Class<?> owner, String name) throws ReflectiveOperationException {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }
}
