package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.mixin.entity.CreeperExplosionAccessor;
import com.axalotl.fabrolia.common.testsupport.TestSources;
import com.google.common.collect.ImmutableList;
import com.mojang.datafixers.util.Either;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Leashable;
import net.minecraft.world.entity.animal.pig.Pig;
import net.minecraft.world.entity.boss.wither.WitherBoss;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.vehicle.boat.Boat;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.Isolated;

import java.util.Deque;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static com.axalotl.fabrolia.common.testsupport.TestSources.section;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.get;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.set;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.unsafe;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that {@code fabrolia$guardTickPassenger} defers newly picked-up passengers
 * needing Main or the global fence to {@code MAIN_SYNC} instead of ticking them on the worker.
 */
@Isolated
@Timeout(15)
final class MainOnlyPassengerDeferralTest {

    @BeforeAll
    static void bootstrapMinecraft() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    @Test
    void passengerGuardChecksMainOnlyDeferralBeforeTakingTickLease() throws Exception {
        String level = TestSources.fabroliaSourceOrThrow("common/mixin/world/ServerLevelMixin.java");
        String passenger = section(level, "private void fabrolia$guardTickPassenger",
                "tickPassenger has removal/vehicle gates");
        int foreignPlayer = passenger.indexOf(
                "if (RegionScheduler.deferForeignPlayerPassenger(vehicle, entity)) return;");
        int mainOnly = passenger.indexOf(
                "if (RegionScheduler.deferMainOnlyPassenger(vehicle, entity)) return;", foreignPlayer);
        int lease = passenger.indexOf("guard.fabrolia$tryBeginTick()", mainOnly);
        assertTrue(foreignPlayer >= 0 && mainOnly > foreignPlayer && lease > mainOnly,
                "newly picked-up fenced/Main-only passengers must defer before taking the tick lease");
    }

    @Test
    void defersSleepingOutsideIslandPassengerToFencedMainSync() throws Exception {
        try (Fixture f = new Fixture()) {
            Boat boat = f.boat();
            ProbeVillager villager = f.villager(Optional.of(new BlockPos(1500, 64, 0)));

            assertTrue(f.onWorker(() -> RegionScheduler.deferMainOnlyPassenger(boat, villager)));
            Object task = f.pollMainSync();
            assertSame(villager, invoke(task, "entity"));
            assertSame(boat, invoke(task, "vehicle"));
            assertEquals(Boolean.TRUE, invoke(task, "allIslandsFenced"));
        }
    }

    @Test
    void defersLeashedOutsideIslandPassengerToFencedMainSync() throws Exception {
        try (Fixture f = new Fixture()) {
            Boat boat = f.boat();
            ProbePig pig = f.pig(new BlockPos(1500, 64, 0));

            assertTrue(f.onWorker(() -> RegionScheduler.deferMainOnlyPassenger(boat, pig)));
            Object task = f.pollMainSync();
            assertSame(pig, invoke(task, "entity"));
            assertSame(boat, invoke(task, "vehicle"));
            assertEquals(Boolean.TRUE, invoke(task, "allIslandsFenced"));
        }
    }

    @Test
    void defersExplosivePassengerLeavingIslandToFencedMainSync() throws Exception {
        try (Fixture f = new Fixture()) {
            Boat boat = f.boat();
            ProbeCreeper creeper = f.creeper(100);

            assertTrue(f.onWorker(() -> RegionScheduler.deferMainOnlyPassenger(boat, creeper)));
            Object task = f.pollMainSync();
            assertSame(creeper, invoke(task, "entity"));
            assertSame(boat, invoke(task, "vehicle"));
            assertEquals(Boolean.TRUE, invoke(task, "allIslandsFenced"));
        }
    }

    @Test
    void defersMainThreadOnlyPassengerSubtreeToMainSync() throws Exception {
        try (Fixture f = new Fixture()) {
            Boat boat = f.boat();
            ProbePig pig = f.pig(null);
            ProbeWither wither = f.wither();
            set(Entity.class, pig, "passengers", ImmutableList.of(wither));

            assertTrue(f.onWorker(() -> RegionScheduler.deferMainOnlyPassenger(boat, pig)));
            Object task = f.pollMainSync();
            assertSame(pig, invoke(task, "entity"));
            assertSame(boat, invoke(task, "vehicle"));
            assertEquals(Boolean.FALSE, invoke(task, "allIslandsFenced"));
        }
    }

    @Test
    void doesNotDeferLocalPassengerOrOffWorkerThread() throws Exception {
        try (Fixture f = new Fixture()) {
            Boat boat = f.boat();
            ProbePig localPig = f.pig(null);
            ProbeVillager foreignVillager = f.villager(Optional.of(new BlockPos(1500, 64, 0)));

            assertFalse(f.onWorker(() -> RegionScheduler.deferMainOnlyPassenger(boat, localPig)));
            assertFalse(RegionScheduler.deferMainOnlyPassenger(boat, foreignVillager),
                    "non-worker threads must never defer");
            assertNull(f.pollMainSync());
        }
    }

    private static Object invoke(Object target, String method) throws Exception {
        var m = target.getClass().getDeclaredMethod(method);
        m.setAccessible(true);
        return m.invoke(target);
    }

    private static final class ProbeVillager extends Villager implements ParallelProcessor.TickGuard {
        Optional<BlockPos> sleeping;
        private ProbeVillager() { super(null, null); }
        @Override public Optional<BlockPos> getSleepingPos() { return sleeping; }
        @Override public EntityTickLease fabrolia$tickLease() { return null; }
        @Override public byte fabrolia$getSyncCache() { return 0; }
        @Override public void fabrolia$setSyncCache(byte value) {}
    }

    private static final class ProbePig extends Pig implements ParallelProcessor.TickGuard {
        Leashable.LeashData leash;
        private ProbePig() { super(null, null); }
        @Override public Optional<BlockPos> getSleepingPos() { return Optional.empty(); }
        @Override public Leashable.LeashData getLeashData() { return leash; }
        @Override public EntityTickLease fabrolia$tickLease() { return null; }
        @Override public byte fabrolia$getSyncCache() { return 0; }
        @Override public void fabrolia$setSyncCache(byte value) {}
    }

    private static final class ProbeCreeper extends Creeper
            implements ParallelProcessor.TickGuard, CreeperExplosionAccessor {
        int radius;
        private ProbeCreeper() { super(null, null); }
        @Override public Optional<BlockPos> getSleepingPos() { return Optional.empty(); }
        @Override public boolean isIgnited() { return true; }
        @Override public int getSwellDir() { return 1; }
        @Override public boolean isPowered() { return false; }
        @Override public int fabrolia$explosionRadius() { return radius; }
        @Override public EntityTickLease fabrolia$tickLease() { return null; }
        @Override public byte fabrolia$getSyncCache() { return 0; }
        @Override public void fabrolia$setSyncCache(byte value) {}
    }

    private static final class ProbeWither extends WitherBoss implements ParallelProcessor.TickGuard {
        private ProbeWither() { super(null, null); }
        @Override public Optional<BlockPos> getSleepingPos() { return Optional.empty(); }
        @Override public EntityTickLease fabrolia$tickLease() { return null; }
        @Override public byte fabrolia$getSyncCache() { return 0; }
        @Override public void fabrolia$setSyncCache(byte value) {}
    }

    private static final class TestLevel extends ServerLevel {
        private TestLevel() { super(null, null, null, null, null, null, null, false); }
        @Override public ResourceKey<Level> dimension() { return Level.OVERWORLD; }
    }

    private static final class Fixture implements AutoCloseable {
        final Object oldPool = get(RegionScheduler.class, null, "pool");
        final Object oldActive = get(RegionScheduler.class, null, "active");
        final Object oldFailure = get(RegionScheduler.class, null, "orphanFatalFailure");
        final Object oldServer = get(ParallelProcessor.class, null, "server");
        final TestLevel level;
        final RegionizedServer runtime;
        final IslandRegistry.PIsland islandA = new IslandRegistry.PIsland(1L, 0L);
        final IslandRegistry.PIsland islandB = new IslandRegistry.PIsland(2L, 0L);
        final Map<ServerLevel, RegionizedServer> levels;
        final Deque<?> mainSync;

        @SuppressWarnings("unchecked")
        Fixture() throws Exception {
            assertNull(oldPool);
            MinecraftServer server = (MinecraftServer) unsafe().allocateInstance(TestDedicatedServer.class);
            set(MinecraftServer.class, server, "serverThread", Thread.currentThread());
            set(ParallelProcessor.class, null, "server", server);
            level = (TestLevel) unsafe().allocateInstance(TestLevel.class);
            set(ServerLevel.class, level, "server", server);
            runtime = new RegionizedServer(level, new RegionGrid(2));
            runtime.asyncActive = true;
            islandA.level = level;
            islandB.level = level;
            var domains = new Long2ObjectOpenHashMap<EpochDomain>();
            domains.put(runtime.regionizer().grid.keyFor(ChunkPos.pack(0, 0)), islandA.domain);
            domains.put(runtime.regionizer().grid.keyFor(ChunkPos.pack(1500 >> 4, 0)), islandB.domain);
            set(RegionizedServer.class, runtime, "cellDomainSnapshot", domains);
            levels = (Map<ServerLevel, RegionizedServer>) get(RegionScheduler.class, null, "PER_LEVEL");
            levels.put(level, runtime);
            RegionWorkerPool pool = new RegionWorkerPool(1);
            set(RegionWorkerPool.class, pool, "running", true);
            set(RegionWorkerPool.class, pool, "accepting", true);
            set(RegionScheduler.class, null, "pool", pool);
            set(RegionScheduler.class, null, "active", true);
            set(RegionScheduler.class, null, "orphanFatalFailure", null);
            mainSync = (Deque<?>) get(RegionScheduler.class, null, "MAIN_SYNC");
            mainSync.clear();
        }

        Boat boat() throws Exception {
            Boat boat = (Boat) unsafe().allocateInstance(Boat.class);
            set(Entity.class, boat, "level", level);
            set(Entity.class, boat, "passengers", ImmutableList.of());
            set(Entity.class, boat, "chunkPosition", ChunkPos.ZERO);
            return boat;
        }

        ProbeVillager villager(Optional<BlockPos> sleeping) throws Exception {
            ProbeVillager v = (ProbeVillager) unsafe().allocateInstance(ProbeVillager.class);
            v.sleeping = sleeping;
            set(Entity.class, v, "level", level);
            set(Entity.class, v, "passengers", ImmutableList.of());
            set(Entity.class, v, "chunkPosition", ChunkPos.ZERO);
            return v;
        }

        ProbePig pig(BlockPos delayedFence) throws Exception {
            ProbePig p = (ProbePig) unsafe().allocateInstance(ProbePig.class);
            if (delayedFence != null) {
                Leashable.LeashData data = (Leashable.LeashData) unsafe().allocateInstance(Leashable.LeashData.class);
                set(Leashable.LeashData.class, data, "delayedLeashInfo", Either.right(delayedFence));
                p.leash = data;
            }
            set(Entity.class, p, "level", level);
            set(Entity.class, p, "passengers", ImmutableList.of());
            set(Entity.class, p, "chunkPosition", ChunkPos.ZERO);
            return p;
        }

        ProbeCreeper creeper(int radius) throws Exception {
            ProbeCreeper c = (ProbeCreeper) unsafe().allocateInstance(ProbeCreeper.class);
            c.radius = radius;
            set(Entity.class, c, "level", level);
            set(Entity.class, c, "passengers", ImmutableList.of());
            set(Entity.class, c, "chunkPosition", ChunkPos.ZERO);
            set(Entity.class, c, "position", Vec3.ZERO);
            set(Entity.class, c, "deltaMovement", Vec3.ZERO);
            return c;
        }

        ProbeWither wither() throws Exception {
            ProbeWither w = (ProbeWither) unsafe().allocateInstance(ProbeWither.class);
            set(Entity.class, w, "level", level);
            set(Entity.class, w, "passengers", ImmutableList.of());
            set(Entity.class, w, "chunkPosition", ChunkPos.ZERO);
            return w;
        }

        boolean onWorker(java.util.function.BooleanSupplier action) throws Exception {
            AtomicBoolean result = new AtomicBoolean();
            AtomicReference<Throwable> error = new AtomicReference<>();
            RegionWorkerThread worker = new RegionWorkerThread(() -> {
                RegionWorkerThread self = (RegionWorkerThread) Thread.currentThread();
                self.currentDomain = islandA.domain;
                try {
                    result.set(action.getAsBoolean());
                } catch (Throwable t) {
                    error.set(t);
                } finally {
                    self.currentDomain = null;
                }
            }, "test-worker");
            worker.start();
            worker.join(5_000L);
            if (error.get() != null) throw new AssertionError(error.get());
            return result.get();
        }

        Object pollMainSync() {
            return mainSync.poll();
        }

        @Override
        public void close() throws Exception {
            mainSync.clear();
            levels.remove(level, runtime);
            set(RegionScheduler.class, null, "pool", oldPool);
            set(RegionScheduler.class, null, "active", oldActive);
            set(RegionScheduler.class, null, "orphanFatalFailure", oldFailure);
            set(ParallelProcessor.class, null, "server", oldServer);
        }
    }
}
