package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.mixin.world.ServerLevelTickPassengerInvoker;
import com.google.common.collect.ImmutableList;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.animal.wolf.Wolf;
import net.minecraft.world.entity.vehicle.boat.Boat;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.Isolated;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.get;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.set;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.unsafe;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Forces the exact order where an unmounted entity queues a root {@code MainSyncTask}
 * ({@code vehicle == null}) and mounts a vehicle before Main drains {@code MAIN_SYNC}.
 */
@Isolated
@Timeout(15)
final class MainSyncMountedEntitySkipTest {

    @BeforeAll
    static void bootstrapMinecraft() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    @Test
    void aMobThatGotOnABoatTakesItsOwedTurnInTheSeat() throws Exception {
        try (Fixture f = new Fixture()) {
            ProbeMob mob = f.mob();
            ProbeVehicle boat = f.vehicle();
            List<Entity> ticked = new ArrayList<>();
            f.level.onTickNonPassenger = ticked::add;

            RegionScheduler.queueMainSyncTick(mob);
            mount(mob, boat);

            assertTrue(RegionScheduler.drainMainSyncTicks());
            assertEquals(List.of(), ticked, "a mounted mob must never run tickNonPassenger");
            assertEquals(List.of(mob), f.level.seated);
            assertEquals(1, mob.despawnChecks);
            assertSame(boat, mob.getVehicle());
        }
    }

    @Test
    void aPlayerWhoGotOnABoatTakesTheOwedTurnInTheSeat() throws Exception {
        try (Fixture f = new Fixture()) {
            ProbePlayer player = f.player();
            ProbeVehicle boat = f.vehicle();
            List<Entity> ticked = new ArrayList<>();
            f.level.onTickNonPassenger = ticked::add;
            AtomicInteger completions = new AtomicInteger();

            RegionScheduler.queueMainSyncGuardedTick(player, () -> true, completions::incrementAndGet);
            mount(player, boat);
            RegionScheduler.queueMainSyncTick(boat);

            assertTrue(RegionScheduler.drainMainSyncTicks());
            assertEquals(1, completions.get(), "A5 fallback ordinal completion must still retire");
            assertEquals(List.of(boat), ticked, "a rider never runs tickNonPassenger");
            assertEquals(List.of(player), f.level.seated);
        }
    }

    @Test
    void dismountsRemovedVehicleAndTicksEntity() throws Exception {
        try (Fixture f = new Fixture()) {
            ProbeMob mob = f.mob();
            ProbeVehicle boat = f.vehicle();
            List<Entity> ticked = new ArrayList<>();
            f.level.onTickNonPassenger = ticked::add;

            RegionScheduler.queueMainSyncTick(mob);
            mount(mob, boat);
            set(Entity.class, boat, "removalReason", Entity.RemovalReason.DISCARDED);

            assertTrue(RegionScheduler.drainMainSyncTicks());
            assertEquals(1, mob.stopRidingCalls);
            assertNull(mob.getVehicle());
            assertEquals(List.of(mob), ticked);
        }
    }

    @Test
    void skipsPortalPendingVehicleWithoutDismounting() throws Exception {
        try (Fixture f = new Fixture()) {
            ProbeMob mob = f.mob();
            ProbeVehicle boat = f.vehicle();
            boat.portalPending = true;
            set(Entity.class, boat, "removalReason", Entity.RemovalReason.CHANGED_DIMENSION);
            List<Entity> ticked = new ArrayList<>();
            f.level.onTickNonPassenger = ticked::add;

            RegionScheduler.queueMainSyncTick(mob);
            mount(mob, boat);

            assertTrue(RegionScheduler.drainMainSyncTicks());
            assertEquals(0, mob.stopRidingCalls, "portal-pending rides must stay mounted for Main's transfer");
            assertSame(boat, mob.getVehicle());
            assertEquals(List.of(), ticked);
            assertEquals(List.of(), f.level.seated);
        }
    }

    private static void mount(Entity passenger, Entity vehicle) throws Exception {
        set(Entity.class, passenger, "vehicle", vehicle);
        set(Entity.class, vehicle, "passengers", ImmutableList.of(passenger));
    }

    private static final class ProbeMob extends Wolf implements ParallelProcessor.TickGuard {
        EntityTickLease lease;
        int despawnChecks;
        int stopRidingCalls;

        private ProbeMob() { super(null, null); }
        @Override public void checkDespawn() { despawnChecks++; }
        @Override public void stopRiding() {
            stopRidingCalls++;
            try { set(Entity.class, this, "vehicle", null); } catch (Exception e) { throw new AssertionError(e); }
        }
        @Override public ChunkPos chunkPosition() { return ChunkPos.ZERO; }
        @Override public EntityTickLease fabrolia$tickLease() { return lease; }
        @Override public byte fabrolia$getSyncCache() { return 0; }
        @Override public void fabrolia$setSyncCache(byte value) {}
        @Override public String toString() { return "ProbeMob#" + getId(); }
    }

    private static final class ProbePlayer extends ServerPlayer implements ParallelProcessor.TickGuard {
        EntityTickLease lease;

        private ProbePlayer() { super(null, null, null, null); }
        @Override public void checkDespawn() {}
        @Override public ChunkPos chunkPosition() { return ChunkPos.ZERO; }
        @Override public EntityTickLease fabrolia$tickLease() { return lease; }
        @Override public byte fabrolia$getSyncCache() { return 0; }
        @Override public void fabrolia$setSyncCache(byte value) {}
        @Override public String toString() { return "ProbePlayer#" + getId(); }
    }

    private static final class ProbeVehicle extends Boat implements ParallelProcessor.TickGuard {
        EntityTickLease lease;
        boolean portalPending;

        private ProbeVehicle() { super(null, null, null); }
        @Override public void checkDespawn() {}
        @Override public ChunkPos chunkPosition() { return ChunkPos.ZERO; }
        @Override public EntityTickLease fabrolia$tickLease() { return lease; }
        @Override public boolean fabrolia$isPortalPending() { return portalPending; }
        @Override public byte fabrolia$getSyncCache() { return 0; }
        @Override public void fabrolia$setSyncCache(byte value) {}
        @Override public String toString() { return "ProbeVehicle#" + getId(); }
    }

    private static final class TestLevel extends ServerLevel implements ServerLevelTickPassengerInvoker {
        Consumer<Entity> onTickNonPassenger = entity -> {};
        List<Entity> seated;

        private TestLevel() { super(null, null, null, null, null, null, null, false); }
        @Override public ResourceKey<Level> dimension() { return Level.OVERWORLD; }
        @Override public void tickNonPassenger(Entity entity) { onTickNonPassenger.accept(entity); }
        @Override public void fabrolia$tickPassenger(Entity vehicle, Entity passenger) { seated.add(passenger); }
    }

    private static final class Fixture implements AutoCloseable {
        final Object oldPool = get(RegionScheduler.class, null, "pool");
        final Object oldActive = get(RegionScheduler.class, null, "active");
        final Object oldFailure = get(RegionScheduler.class, null, "orphanFatalFailure");
        final Object oldServer = get(ParallelProcessor.class, null, "server");
        final TestLevel level;
        final RegionizedServer runtime;
        final IslandRegistry.PIsland island = new IslandRegistry.PIsland(1L, 0L);
        final Map<ServerLevel, RegionizedServer> levels;
        int nextEntityId = 1;

        @SuppressWarnings("unchecked")
        Fixture() throws Exception {
            assertNull(oldPool);
            MinecraftServer server = (MinecraftServer) unsafe().allocateInstance(TestDedicatedServer.class);
            set(MinecraftServer.class, server, "serverThread", Thread.currentThread());
            set(ParallelProcessor.class, null, "server", server);
            level = (TestLevel) unsafe().allocateInstance(TestLevel.class);
            set(ServerLevel.class, level, "server", server);
            level.seated = new ArrayList<>();
            runtime = new RegionizedServer(level, new RegionGrid(3));
            runtime.asyncActive = true;
            island.level = level;
            ((Long2ObjectOpenHashMap<IslandRegistry.PIsland>) get(
                    IslandRegistry.class, runtime.islandRegistry, "islands")).put(island.id, island);
            var domains = new Long2ObjectOpenHashMap<EpochDomain>();
            domains.put(0L, island.domain);
            set(RegionizedServer.class, runtime, "cellDomainSnapshot", domains);
            levels = (Map<ServerLevel, RegionizedServer>) get(RegionScheduler.class, null, "PER_LEVEL");
            levels.put(level, runtime);
            RegionWorkerPool pool = new RegionWorkerPool(1);
            set(RegionWorkerPool.class, pool, "running", true);
            set(RegionWorkerPool.class, pool, "accepting", true);
            set(RegionScheduler.class, null, "pool", pool);
            set(RegionScheduler.class, null, "active", true);
            set(RegionScheduler.class, null, "orphanFatalFailure", null);
        }

        ProbeMob mob() throws Exception {
            ProbeMob mob = (ProbeMob) unsafe().allocateInstance(ProbeMob.class);
            mob.lease = new EntityTickLease();
            set(Entity.class, mob, "id", nextEntityId++);
            set(Entity.class, mob, "level", level);
            set(Entity.class, mob, "passengers", ImmutableList.of());
            set(Entity.class, mob, "chunkPosition", ChunkPos.ZERO);
            return mob;
        }

        ProbePlayer player() throws Exception {
            ProbePlayer player = (ProbePlayer) unsafe().allocateInstance(ProbePlayer.class);
            player.lease = new EntityTickLease();
            set(Entity.class, player, "id", nextEntityId++);
            set(Entity.class, player, "level", level);
            set(Entity.class, player, "passengers", ImmutableList.of());
            set(Entity.class, player, "chunkPosition", ChunkPos.ZERO);
            return player;
        }

        ProbeVehicle vehicle() throws Exception {
            ProbeVehicle boat = (ProbeVehicle) unsafe().allocateInstance(ProbeVehicle.class);
            boat.lease = new EntityTickLease();
            set(Entity.class, boat, "id", nextEntityId++);
            set(Entity.class, boat, "level", level);
            set(Entity.class, boat, "passengers", ImmutableList.of());
            set(Entity.class, boat, "chunkPosition", ChunkPos.ZERO);
            return boat;
        }

        @Override
        public void close() throws Exception {
            RegionScheduler.MainSyncService.INSTANCE.clearAll();
            RegionScheduler.MainTrackingService.INSTANCE.clearAll();
            island.unitClaim.set(false);
            levels.remove(level, runtime);
            set(RegionScheduler.class, null, "pool", oldPool);
            set(RegionScheduler.class, null, "active", oldActive);
            set(RegionScheduler.class, null, "orphanFatalFailure", oldFailure);
            set(ParallelProcessor.class, null, "server", oldServer);
        }
    }
}
