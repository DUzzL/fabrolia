package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.config.FabroliaConfig;
import com.axalotl.fabrolia.common.testsupport.TestSources;
import com.google.common.collect.ImmutableList;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.thread.BlockableEventLoop;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.vehicle.boat.Boat;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.Isolated;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.get;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.set;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.unsafe;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Forces the exact race where Physical Main enters {@code AsyncIslandPlayerLifecycle.begin}
 * without a pre-acquired fence and an island worker mounts the player while Main waits in
 * {@code IslandCommands.quiesceAllExcept(null)}.
 */
@Isolated
@Timeout(15)
final class AsyncIslandPlayerLifecycleRideChangeTest {

    @BeforeAll
    static void bootstrapMinecraft() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    @Test
    void survivesPlayerMountingVehicleWhileMainWaitsForLifecycleFence() throws Exception {
        try (Fixture f = new Fixture()) {
            ProbePlayer player = f.attachedPlayer("P1", 1L);
            Boat boat = f.boat();

            CountDownLatch claimHeld = new CountDownLatch(1);
            AtomicReference<Throwable> workerFailure = new AtomicReference<>();
            RegionWorkerThread worker = new RegionWorkerThread(() -> {
                assertTrue(f.island.tryClaimAutonomousWork());
                f.island.noteClaim("test-mount-during-fence-wait");
                claimHeld.countDown();
                try {
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (f.runtime.globalFenceIntentReceipt() == null && System.nanoTime() < deadline) {
                        Thread.onSpinWait();
                    }
                    assertNotNull(f.runtime.globalFenceIntentReceipt(),
                            "Main must enter quiesceAllExcept(null) after snapshotting before");
                    // Island worker legitimately mounts the A5-owned player before finishing its unit.
                    set(Entity.class, player, "vehicle", boat);
                    set(Entity.class, boat, "passengers", ImmutableList.of(player));
                } catch (Throwable t) {
                    workerFailure.set(t);
                } finally {
                    f.island.clearClaim();
                    f.island.unitClaim.set(false);
                }
            }, "test-mount-worker");

            worker.start();
            try {
                assertTrue(claimHeld.await(5, TimeUnit.SECONDS));
                var scope = AsyncIslandPlayerLifecycle.begin(
                        RegionalPlayerEntityTicksV2.LifecycleMutationKind.HARD_EXIT, player);
                try {
                    assertTrue(IslandCommands.fenceWindowHeld(), "Main must hold the global fence");
                    assertTrue(player.lifecycle > 0, "lifecycle epoch must advance for the mounted player");
                    assertTrue(player.state.lifecycleInvalidated);
                    assertTrue(player.state.hardLifecycleExitPending);
                } finally {
                    assertNull(scope.finish(null));
                }
            } finally {
                worker.join(5_000L);
            }
            assertNull(workerFailure.get());
            assertNull(RegionScheduler.workerFailureOrNull(), "valid mount before fence must not fail-stop");
        }
    }

    @Test
    void capturesBystanderPlayerAddedToRideComponentWhileMainWaited() throws Exception {
        try (Fixture f = new Fixture()) {
            ProbePlayer explicit = f.attachedPlayer("P1", 1L);
            ProbePlayer bystander = f.attachedPlayer("P2", 2L);
            Boat boat = f.boat();

            CountDownLatch claimHeld = new CountDownLatch(1);
            AtomicReference<Throwable> workerFailure = new AtomicReference<>();
            RegionWorkerThread worker = new RegionWorkerThread(() -> {
                assertTrue(f.island.tryClaimAutonomousWork());
                f.island.noteClaim("test-bystander-during-fence-wait");
                claimHeld.countDown();
                try {
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (f.runtime.globalFenceIntentReceipt() == null && System.nanoTime() < deadline) {
                        Thread.onSpinWait();
                    }
                    assertNotNull(f.runtime.globalFenceIntentReceipt());
                    set(Entity.class, explicit, "vehicle", boat);
                    set(Entity.class, bystander, "vehicle", boat);
                    set(Entity.class, boat, "passengers", ImmutableList.of(explicit, bystander));
                } catch (Throwable t) {
                    workerFailure.set(t);
                } finally {
                    f.island.clearClaim();
                    f.island.unitClaim.set(false);
                }
            }, "test-bystander-worker");

            worker.start();
            try {
                assertTrue(claimHeld.await(5, TimeUnit.SECONDS));
                var scope = AsyncIslandPlayerLifecycle.begin(
                        RegionalPlayerEntityTicksV2.LifecycleMutationKind.HARD_EXIT, explicit);
                try {
                    assertTrue(explicit.state.hardLifecycleExitPending, "explicit root gets HARD_EXIT");
                    assertTrue(bystander.state.lifecycleInvalidated, "post-fence bystander must be invalidated too");
                    assertFalse(bystander.state.hardLifecycleExitPending, "bystander receives SOFT_HANDOFF only");
                    assertEquals(1L, explicit.lifecycle);
                    assertEquals(1L, bystander.lifecycle);
                } finally {
                    assertNull(scope.finish(null));
                }
            } finally {
                worker.join(5_000L);
            }
            assertNull(workerFailure.get());
            assertNull(RegionScheduler.workerFailureOrNull());
        }
    }

    @Test
    void mainPearlLandingFencesBeforeTouchingOwner() throws Exception {
        String pearl = TestSources.fabroliaSourceOrThrow("common/mixin/entity/ThrownEnderpearlMixin.java");
        int wrap = pearl.indexOf("@WrapMethod(method = \"onHit\")");
        int workerSkip = pearl.indexOf("Thread.currentThread() instanceof RegionWorkerThread", wrap);
        int fence = pearl.indexOf("AsyncIslandPlayerTicks.runFencedMainMutation(", workerSkip);
        int route = pearl.indexOf("fabrolia$routePlayerTeleportToMain", fence);
        assertTrue(wrap >= 0 && workerSkip > wrap && fence > workerSkip && route > fence,
                "Physical Main pearl landing must take the global fence before touching the owner");
    }

    private static final class ProbeLevel extends ServerLevel {
        MinecraftServer server;
        private ProbeLevel() { super(null, null, null, null, null, null, null, false); }
        @Override public MinecraftServer getServer() { return server; }
        @Override public ResourceKey<Level> dimension() { return Level.OVERWORLD; }
    }

    private static final class ProbePlayer extends ServerPlayer
            implements AsyncIslandPlayerAccess, PlayerTickPhaseStamp {
        AsyncIslandPlayerTicks.PlayerState state;
        ServerLevel localLevel;
        String name;
        long lifecycle;
        private ProbePlayer() { super(null, null, null, null); }
        @Override public ServerLevel level() { return localLevel; }
        @Override public String getScoreboardName() { return name; }
        @Override public AsyncIslandPlayerTicks.PlayerState fabrolia$asyncIslandPlayerState() { return state; }
        @Override public long fabrolia$playerLifecycleEpoch() { return lifecycle; }
        @Override public void fabrolia$bumpPlayerLifecycleEpoch() { lifecycle++; }
    }

    private static final class Fixture implements AutoCloseable {
        final Object oldPool = get(RegionScheduler.class, null, "pool");
        final Object oldActive = get(RegionScheduler.class, null, "active");
        final Object oldFailure = get(RegionScheduler.class, null, "orphanFatalFailure");
        final Object oldSchedulerServer = get(RegionScheduler.class, null, "server");
        final Object oldServer = get(ParallelProcessor.class, null, "server");
        final Object oldEnabled = get(RegionalPlayerEntityTicksV2.class, null, "enabled");
        final boolean oldThreading = FabroliaConfig.enableRegionThreading;
        final MinecraftServer server;
        final ProbeLevel level;
        final RegionizedServer runtime;
        final IslandRegistry.PIsland island = new IslandRegistry.PIsland(1L, 0L);
        final Map<ServerLevel, RegionizedServer> levels;

        @SuppressWarnings("unchecked")
        Fixture() throws Exception {
            assertNull(oldPool);
            server = (MinecraftServer) unsafe().allocateInstance(TestDedicatedServer.class);
            set(MinecraftServer.class, server, "serverThread", Thread.currentThread());
            set(MinecraftServer.class, server, "levels", Map.of());
            set(BlockableEventLoop.class, server, "pendingRunnables", new ConcurrentLinkedQueue<>());
            set(ParallelProcessor.class, null, "server", server);
            set(RegionScheduler.class, null, "server", server);
            set(RegionalPlayerEntityTicksV2.class, null, "enabled", true);
            AsyncIslandPlayerTicks.classifyAsRealPlayerForTest(ProbePlayer.class);
            FabroliaConfig.enableRegionThreading = true;

            level = (ProbeLevel) unsafe().allocateInstance(ProbeLevel.class);
            level.server = server;
            set(ServerLevel.class, level, "server", server);
            runtime = new RegionizedServer(level, new RegionGrid(2));
            runtime.asyncActive = true;
            island.level = level;
            ((Long2ObjectOpenHashMap<IslandRegistry.PIsland>) get(
                    IslandRegistry.class, runtime.islandRegistry, "islands")).put(island.id, island);
            set(IslandRegistry.class, runtime.islandRegistry, "identitySnapshot", List.of(island));

            levels = (Map<ServerLevel, RegionizedServer>) get(RegionScheduler.class, null, "PER_LEVEL");
            levels.put(level, runtime);
            RegionWorkerPool pool = new RegionWorkerPool(1);
            set(RegionWorkerPool.class, pool, "running", true);
            set(RegionWorkerPool.class, pool, "accepting", true);
            set(RegionScheduler.class, null, "pool", pool);
            set(RegionScheduler.class, null, "active", true);
            set(RegionScheduler.class, null, "orphanFatalFailure", null);
        }

        ProbePlayer attachedPlayer(String name, long sessionEpoch) throws Exception {
            ProbePlayer p = (ProbePlayer) unsafe().allocateInstance(ProbePlayer.class);
            p.name = name;
            p.localLevel = level;
            p.state = new AsyncIslandPlayerTicks.PlayerState();
            set(Entity.class, p, "uuid", UUID.randomUUID());
            set(Entity.class, p, "level", level);
            set(Entity.class, p, "passengers", ImmutableList.of());
            set(Entity.class, p, "chunkPosition", ChunkPos.ZERO);
            ServerGamePacketListenerImpl listener =
                    (ServerGamePacketListenerImpl) unsafe().allocateInstance(ServerGamePacketListenerImpl.class);
            listener.player = p;
            p.connection = listener;
            var owner = new IslandPlayerTurnSession.OwnerStamp(
                    p, listener, island, island.id, island.gen, island.domain,
                    0L, sessionEpoch, IslandPlayerTurnSession.PlayerKind.REAL);
            assertTrue(p.state.session.attach(owner));
            return p;
        }

        Boat boat() throws Exception {
            Boat boat = (Boat) unsafe().allocateInstance(Boat.class);
            set(Entity.class, boat, "uuid", UUID.randomUUID());
            set(Entity.class, boat, "level", level);
            set(Entity.class, boat, "passengers", ImmutableList.of());
            set(Entity.class, boat, "chunkPosition", ChunkPos.ZERO);
            return boat;
        }

        @Override
        public void close() throws Exception {
            island.clearClaim();
            island.unitClaim.set(false);
            levels.remove(level, runtime);
            AsyncIslandPlayerTicks.classifyAsRealPlayerForTest(null);
            FabroliaConfig.enableRegionThreading = oldThreading;
            set(RegionalPlayerEntityTicksV2.class, null, "enabled", oldEnabled);
            set(RegionScheduler.class, null, "pool", oldPool);
            set(RegionScheduler.class, null, "active", oldActive);
            set(RegionScheduler.class, null, "orphanFatalFailure", oldFailure);
            set(RegionScheduler.class, null, "server", oldSchedulerServer);
            set(ParallelProcessor.class, null, "server", oldServer);
        }
    }
}
