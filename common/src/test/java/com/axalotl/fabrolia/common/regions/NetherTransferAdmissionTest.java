package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.api.utils.SyncItemPickup;
import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.api.FabroliaIslandApi;
import com.axalotl.fabrolia.common.mixin.entity.EntityLevelCallbackAccessor;
import com.axalotl.fabrolia.common.mixin.entity.EntityMixin;
import com.google.common.collect.ImmutableList;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.entity.EntityInLevelCallback;
import net.minecraft.world.phys.Vec3;
import com.axalotl.fabrolia.common.testsupport.TestSources;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.field;

/** Real core claims and reservation admission, without simulating a Minecraft world tick. */
@Isolated
class NetherTransferAdmissionTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void aQuiescentPortalContinuationKeepsItsOwnerDuringRegionRetirement() throws Exception {
        try (Fixture fixture = new Fixture()) {
            field(RegionScheduler.class, "active").set(null, false);
            field(RegionScheduler.class, "pool").set(null, null);
            // As in stopOutsideLifecycleLock: the server identity outlives active workers.
            field(MinecraftServer.class, "levels").set(fixture.server, Map.of(Level.OVERWORLD, fixture.level));
            var changes = new java.util.ArrayList<String>();
            FlatOwnerTasks.start(fixture.server);
            try {
                FlatOwnerTasks.closeAdmission();
                assertNull(FlatOwnerTasks.finish(null));
                try (Fixture.Claim claim = fixture.attach(fixture.tryClaims(List.of(
                        new NetherPortalPreparation.ChunkRef(fixture.level, 0L)), true))) {
                    assertTrue(NetherPortalTransfers.owns(fixture.level, BlockPos.ZERO));
                    FabroliaIslandApi.executeOnOwner(fixture.level, BlockPos.ZERO, () -> changes.add("position"));
                    FabroliaIslandApi.executeOnOwner(fixture.entity, () -> changes.add("entity"));
                }
                assertThrows(java.util.concurrent.RejectedExecutionException.class,
                        () -> FabroliaIslandApi.executeOnOwner(fixture.level, BlockPos.ZERO, () -> changes.add("late")));
                assertEquals(List.of("position", "entity"), changes);
            } finally {
                FlatOwnerTasks.retire();
            }
        }
    }

    @Test
    void entityLookupFailureCancelsTheOwnerCallbackBeforeEntry() throws Exception {
        try (Fixture fixture = new Fixture()) {
            field(RegionScheduler.class, "pool").set(null, null);
            field(RegionScheduler.class, "active").set(null, false);
            var failure = new IllegalStateException("entity level lookup failed");
            var cancellation = new AtomicReference<Throwable>();
            fixture.entity.levelFailure = failure;
            Runnable callback = RegionScheduler.cancellableRoot(() -> fail("no owner was resolved"), cancellation::set);
            assertSame(failure, assertThrows(IllegalStateException.class,
                    () -> FabroliaIslandApi.executeOnOwner(fixture.entity, callback)));
            assertSame(failure, RegionScheduler.workerFailureOrNull());
            assertSame(failure, cancellation.get());
        }
    }

    @Test
    void mainFenceBetweenRootAndPassengerChecksDoesNotRevokeHeldClaims() throws Exception {
        try (Fixture fixture = new Fixture()) {
            CountDownLatch checkedRoot = new CountDownLatch(1);
            CountDownLatch publishedFence = new CountDownLatch(1);
            AtomicReference<Throwable> failure = new AtomicReference<>();
            AtomicBoolean reserved = new AtomicBoolean();
            fixture.entity.beforeSecondPositionRead = () -> {
                checkedRoot.countDown();
                await(publishedFence);
            };
            Thread worker = new RegionWorkerThread(() -> {
                try (Fixture.Claim claim = fixture.acquire()) {
                    assertTrue(NetherPortalTransfers.owns(fixture.level, BlockPos.ZERO));
                    reserved.set(claim.reservation.reserveExecution());
                    assertTrue(NetherPortalTransfers.owns(fixture.entity));
                } catch (Throwable thrown) {
                    failure.set(thrown);
                }
            }, "nether-admission-regression");
            Object receipt = new Object();
            worker.start();
            try {
                assertTrue(checkedRoot.await(5, TimeUnit.SECONDS), "reservation did not reach the ownership boundary");
                fixture.runtime.installGlobalFenceIntent(receipt);
                assertTrue(fixture.owner.unitClaim.get());
                assertSame(worker, fixture.owner.claimHolder);
                publishedFence.countDown();
                worker.join(5_000L);
                assertFalse(worker.isAlive(), "reservation did not release its held claims");
                if (failure.get() != null) throw new AssertionError(failure.get());
                assertTrue(reserved.get(), "admission intent must not revoke existing source custody");
            } finally {
                publishedFence.countDown();
                worker.join(5_000L);
                fixture.runtime.clearGlobalFenceIntent(receipt);
            }
        }
    }

    @Test
    void anEarlierMainFenceStillRefusesNewClaims() throws Exception {
        try (Fixture fixture = new Fixture()) {
            Object receipt = new Object();
            fixture.runtime.installGlobalFenceIntent(receipt);
            try {
                assertNull(fixture.tryClaims());
                assertFalse(fixture.owner.unitClaim.get());
            } finally {
                fixture.runtime.clearGlobalFenceIntent(receipt);
            }
        }
    }

    @Test
    void mainUnloadsTheExactSourceBeforeTheWorkerAcquiresClaims() throws Exception {
        try (Fixture fixture = new Fixture()) {
            TestEntity source = fixture.entity;
            Object transfer = fixture.newTransfer();
            Method beginAttempt = fixture.transferMethod("beginAttempt");
            Method endAttempt = fixture.transferMethod("endAttempt");
            Method cancel = fixture.transferMethod("cancel", Throwable.class);

            assertTrue(RegionalPlayerEntityTicksV2.isPhysicalServerThread(fixture.level.getServer()));
            assertTrue(IslandCommands.tryMainClaim(fixture.owner));
            try (AutoCloseable releaseClaim = () -> IslandCommands.mainRelease(fixture.owner);
                 AutoCloseable releaseCapture = () -> cancel.invoke(transfer, (Object) null)) {
                assertTrue(RegionScheduler.ownsCurrentContext(fixture.level, source.blockPosition()));
                assertTrue((boolean) fixture.transferMethod("captureTree", Entity.class).invoke(transfer, source));
                Field players = field(fixture.transferType, "players");
                var reservation = NetherPortalPlayerAccess.reserve(source, transfer);
                assertNotNull(reservation);
                players.set(transfer, reservation);

                TestEntity clone = fixture.newEntity(source.getUUID());
                assertFalse(NetherPortalTransfers.cancelForUnload(clone), "a matching UUID is not source identity");

                var attempting = new CountDownLatch(1);
                var tryClaims = new CountDownLatch(1);
                var attempt = new FutureTask<Void>(() -> {
                    assertThrows(IllegalStateException.class, () -> NetherPortalTransfers.cancelForUnload(source));
                    assertTrue((boolean) beginAttempt.invoke(transfer), "refused unloads must not cancel the source");
                    try {
                        attempting.countDown();
                        assertTrue(tryClaims.await(5, TimeUnit.SECONDS), "Main waited for the unfinished attempt");
                        try (var claims = fixture.tryClaims()) {
                            assertNull(claims, "Main still owns the source claim");
                        }
                    } finally {
                        endAttempt.invoke(transfer);
                    }
                    return null;
                });
                Thread.ofPlatform().daemon().start(attempt);
                try (AutoCloseable finishAttempt = () -> {
                    tryClaims.countDown();
                    attempt.get(5, TimeUnit.SECONDS);
                }) {
                    assertTrue(attempting.await(5, TimeUnit.SECONDS), "worker did not reach the pre-claim window");
                    assertTrue(NetherPortalTransfers.cancelForUnload(source), "Main can unload before the attempt ends");
                    assertTrue(NetherPortalTransfers.cancelForUnload(source), "the cancellation still authorizes unload");
                    assertTrue(source.fabrolia$isPortalPending(), "the unfinished attempt still holds source protection");
                    assertSame(transfer, NetherPortalPlayerAccess.requestForLifecycle(source));

                    var contender = new FutureTask<>(() -> (boolean) beginAttempt.invoke(transfer));
                    Thread.ofPlatform().daemon().start(contender);
                    assertFalse(contender.get(5, TimeUnit.SECONDS), "no other worker may start a cancelled transfer");

                    source.setRemoved(Entity.RemovalReason.UNLOADED_TO_CHUNK);
                    assertEquals(Entity.RemovalReason.UNLOADED_TO_CHUNK, source.getRemovalReason());
                }

                assertFalse(source.fabrolia$isPortalPending());
                assertNull(NetherPortalPlayerAccess.requestForLifecycle(source));
                NetherPortalTransfers.forEachPendingSourceChunk(fixture.level, chunk -> fail("stale source chunk " + chunk));
            }
        }
    }

    /** A command moves the rider of a cart that waits for its Nether side: the whole crossing gives way. */
    @Test
    void aCapturedPassengerCancelsTheCrossingOfItsVehicle() throws Exception {
        try (Fixture fixture = new Fixture()) {
            TestEntity vehicle = fixture.entity;
            TestEntity rider = fixture.newEntity(UUID.randomUUID());
            field(Entity.class, "passengers").set(vehicle, ImmutableList.of(rider));
            Object transfer = fixture.newTransfer();
            assertTrue(IslandCommands.tryMainClaim(fixture.owner));
            try (AutoCloseable releaseClaim = () -> IslandCommands.mainRelease(fixture.owner)) {
                assertTrue((boolean) fixture.transferMethod("captureTree", Entity.class).invoke(transfer, vehicle));
                assertTrue(rider.fabrolia$isPortalPending());

                NetherPortalTransfers.cancelForLifecycle(fixture.newEntity(rider.getUUID()));
                assertTrue(vehicle.fabrolia$isPortalPending(), "the copy on the other side is not the captured rider");

                NetherPortalTransfers.cancelForLifecycle(rider);
                assertFalse(rider.fabrolia$isPortalPending());
                assertFalse(vehicle.fabrolia$isPortalPending());
                NetherPortalTransfers.forEachPendingSourceChunk(fixture.level, chunk -> fail("stale source chunk " + chunk));
            }
        }
    }

    /**
     * The portal renews a cooldown for as long as the entity touches it. A crossing that has started one and then does
     * not take place would keep a cart, an item or a mob at rest in the portal for ever, also after a restart.
     */
    @Test
    void whatDoesNotCrossGetsBackTheCooldownFromBefore() throws Exception {
        try (Fixture fixture = new Fixture()) {
            TestEntity vehicle = fixture.entity;
            TestEntity rider = fixture.newEntity(UUID.randomUUID());
            field(Entity.class, "passengers").set(vehicle, ImmutableList.of(rider));
            assertTrue(IslandCommands.tryMainClaim(fixture.owner));
            try (AutoCloseable releaseClaim = () -> IslandCommands.mainRelease(fixture.owner)) {
                fixture.waitInPortal(vehicle, 3);
                assertEquals(3, NetherPortalTransfers.cooldownBeforeCrossing(vehicle, 300), "what a save writes");
                assertEquals(7, NetherPortalTransfers.cooldownBeforeCrossing(rider, 7), "only the vehicle has started one");
                assertEquals(7, NetherPortalTransfers.cooldownBeforeCrossing(fixture.newEntity(vehicle.getUUID()), 7), "nor the copy");
                NetherPortalTransfers.cancelForTeleport(rider);
                assertEquals(3, vehicle.getPortalCooldown(), "the cart stays");
                assertEquals(5, NetherPortalTransfers.cooldownBeforeCrossing(vehicle, 5));

                fixture.waitInPortal(vehicle, 3);
                NetherPortalTransfers.cancelForLifecycle(rider);
                assertEquals(3, vehicle.getPortalCooldown(), "its rider got off");

                fixture.waitInPortal(vehicle, 3);
                NetherPortalTransfers.cancelForTeleport(vehicle);
                assertEquals(300, vehicle.getPortalCooldown(), "in vanilla the command moves it from the other side");

                Object entered = fixture.waitInPortal(vehicle, 3);
                field(fixture.transferType, "bodyEntered").setBoolean(entered, true);
                assertEquals(300, NetherPortalTransfers.cooldownBeforeCrossing(vehicle, 300), "a player keeps its object");
                field(fixture.transferType, "bodyEntered").setBoolean(entered, false);
                Throwable failure = new IllegalStateException("another island failed");
                assertSame(failure, NetherPortalTransfers.cancelFailedGeneration(failure));
                assertEquals(3, vehicle.getPortalCooldown(), "what the save after a crash finds");
                assertFalse(vehicle.fabrolia$isPortalPending());
            }
        }
    }

    /** Without it the copy exists in both dimensions, or the crossing takes the entity away from the command's place. */
    @Test
    void aTeleportOrKillCommandCancelsTheWaitingCrossingFirst() throws Exception {
        String entity = TestSources.commonSource("mixin/entity/EntityMixin.java");
        String teleport = TestSources.section(entity, "private Entity fabrolia$teleport(", "@WrapMethod");
        int cancel = teleport.indexOf("NetherPortalTransfers.cancelForTeleport(");
        assertTrue(cancel >= 0 && cancel < teleport.indexOf("original.call(transition)"));
        String gate = TestSources.section(entity, "private Entity fabrolia$teleportOnMain(", "@Unique");
        assertEquals(2, TestSources.occurrences(gate, "fabrolia$teleport(transition, original)"));
        assertFalse(gate.contains("original.call(transition)"));
        String removal = TestSources.section(entity, "private void setRemoved(", "@Unique");
        assertTrue(removal.contains("|| reason == Entity.RemovalReason.CHANGED_DIMENSION;"));
        String kill = TestSources.commonSource("mixin/commands/KillCommandMixin.java");
        // For a player who has just crossed it would fail, and with it the rest of /kill @a.
        int given = kill.indexOf("if (!(entity instanceof ServerPlayer)) NetherPortalTransfers.cancelForTeleport(entity);");
        assertTrue(given >= 0 && given < kill.indexOf("original.call(entity, level)"), "a waiting mob survived /kill");
    }

    @Test
    void aPassengerOutsideTheHeldFootprintStillFailsClosed() throws Exception {
        try (Fixture fixture = new Fixture()) {
            sun.misc.Unsafe unsafe = (sun.misc.Unsafe) field(sun.misc.Unsafe.class, "theUnsafe").get(null);
            TestEntity passenger = (TestEntity) unsafe.allocateInstance(TestEntity.class);
            passenger.guard = new SyncItemPickup.Guard();
            field(Entity.class, "level").set(passenger, fixture.level);
            field(Entity.class, "passengers").set(passenger, ImmutableList.of());
            passenger.location = new BlockPos(512, 0, 0);
            field(Entity.class, "passengers").set(fixture.entity, ImmutableList.of(passenger));
            try (Fixture.Claim claim = fixture.acquire()) {
                assertTrue(NetherPortalTransfers.owns(fixture.entity));
                assertThrows(IllegalStateException.class, claim.reservation::reserveExecution);
            }
        }
    }

    /**
     * 2026-10-04 production crash: Main's heal DONE_SEAL (or a refused stale
     * claimant's transient claim transaction) landed on a claimed island's
     * region between the attempt's validation and reserveExecution, and the
     * held authority read false. The transaction is opened here through the
     * main-safe receipt API only as a deterministic way to raise that signal.
     */
    @Test
    void transientRegionSignalsRefuseAdmissionButNeverRevokeHeldAuthority() throws Exception {
        try (Fixture fixture = new Fixture()) {
            Region region = fixture.runtime.regionizer().regionForChunk(0L);
            assertSame(fixture.owner.domain, region.domain);
            long epoch = region.domain.epoch;
            synchronized (region.admissionLock) {
                assertTrue(region.tryOpenMainSafeBodyTransaction(region.domain, epoch));
            }
            try {
                assertNull(fixture.tryClaims(), "a live region receipt still refuses NEW admission");
                assertFalse(fixture.owner.unitClaim.get());
            } finally {
                region.finishClaimTransaction();
            }
            synchronized (region.admissionLock) {
                assertTrue(region.tryBeginDoneSeal(epoch));
            }
            try {
                assertNull(fixture.tryClaims(), "a held done seal still refuses NEW admission");
                assertFalse(fixture.owner.unitClaim.get());
            } finally {
                region.releaseDoneSeal();
            }
            try (Fixture.Claim claim = fixture.acquire()) {
                synchronized (region.admissionLock) {
                    assertTrue(region.tryBeginDoneSeal(epoch));
                    assertTrue(region.tryOpenMainSafeBodyTransaction(region.domain, epoch));
                }
                try {
                    assertTrue(NetherPortalTransfers.owns(fixture.level, BlockPos.ZERO));
                    assertTrue(claim.reservation.reserveExecution(),
                            "held island claims must keep exact transfer authority");
                    assertTrue(NetherPortalTransfers.owns(fixture.entity));
                } finally {
                    region.finishClaimTransaction();
                    region.releaseDoneSeal();
                }
            }
        }
    }

    /** Vanilla ends a crossing in the tick it began in; at the boundary behind that tick the islands still run it. */
    @Test
    void theMainPartOfACrossingRunsBeforeTheNextTickStarts() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.pool.start();
            try {
                var ran = new java.util.concurrent.atomic.AtomicInteger();
                fixture.queueMainPart(ran::incrementAndGet, 4 << 3);
                assertTrue(fixture.arrival.tryClaimAutonomousWork());
                NetherPortalTransfers.serviceMain(fixture.server);
                assertEquals(0, ran.get(), "the destination runs its unit");
                fixture.arrival.unitClaim.set(false);
                assertFalse(NetherPortalTransfers.holdsNextTick(fixture.server));
                assertEquals(1, ran.get(), "the unit has ended when the next tick is due");
                assertEquals(0L, fixture.fences());

                // An island that needs longer than a tick starts its next unit at once: Main has to ask for it.
                fixture.queueMainPart(ran::incrementAndGet, 4 << 3);
                CountDownLatch started = new CountDownLatch(1);
                Thread unit = new Thread(() -> {
                    if (!fixture.arrival.tryClaimAutonomousWork()) throw new AssertionError("no unit");
                    started.countDown();
                    for (int i = 0; i < 20_000 && !fixture.arrival.claimInterestAnnounced(); i++)
                        java.util.concurrent.locks.LockSupport.parkNanos(100_000L);
                    fixture.arrival.unitClaim.set(false);
                });
                unit.start();
                await(started);
                assertFalse(NetherPortalTransfers.holdsNextTick(fixture.server));
                assertEquals(2, ran.get());
                unit.join(5_000L);
                assertFalse(fixture.arrival.unitClaim.get());
            } finally {
                fixture.pool.stop();
            }
        }
    }

    /** Vanilla's triggers end the teleport itself: no unit, and so no command, may get the player before them. */
    @Test
    void theIslandsOfACrossingStayWithMainUntilTheTriggersHaveRun() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.pool.start();
            try {
                List<String> steps = new java.util.ArrayList<>();
                java.util.function.Function<String, Runnable> step = name ->
                        () -> steps.add(name + (fixture.arrival.unitClaim.get() ? "" : " (the island is free)"));
                var reservation = fixture.queueMainPart(step.apply("packets"), 4 << 3);
                field(reservation.getClass(), "releaseSource").set(reservation, step.apply("source"));
                field(reservation.getClass(), "arrived").set(reservation,
                        new java.util.ArrayList<>(List.of(step.apply("triggers"))));
                assertFalse(NetherPortalTransfers.holdsNextTick(fixture.server));
                assertEquals(List.of("packets", "source", "triggers"), steps);
                assertFalse(fixture.arrival.unitClaim.get());
            } finally {
                fixture.pool.stop();
            }
        }
    }

    /** In vanilla a crossing is over before a command block at its exit runs. */
    @Test
    void aCommandOfTheArrivalIslandRunsAfterTheCrossing() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.pool.start();
            try {
                List<String> steps = new java.util.ArrayList<>();
                var reservation = fixture.queueMainPart(() -> steps.add("packets"), 4 << 3);
                field(reservation.getClass(), "arrived").set(reservation,
                        new java.util.ArrayList<Runnable>(List.of(() -> steps.add("triggers"))));
                fixture.command(fixture.arrival, () -> steps.add("command"));
                assertFalse(NetherPortalTransfers.holdsNextTick(fixture.server));
                assertEquals(List.of("packets", "triggers", "command"), steps);
            } finally {
                fixture.pool.stop();
            }
        }
    }

    /** The same goes for a command of Main itself: from the console, a player or a function. */
    @Test
    void aCommandOfMainRunsAfterTheCrossing() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.pool.start();
            try {
                List<String> steps = new java.util.ArrayList<>();
                fixture.queueMainPart(() -> steps.add("packets"), 4 << 3);
                AsyncIslandPlayerTicks.runFencedMainMutation("console", () -> {
                    IslandCommands.settleHandedOver();
                    steps.add("command");
                });
                assertEquals(List.of("packets", "command"), steps);
            } finally {
                fixture.pool.stop();
            }
        }
    }

    /** A command that a mod runs there needs all islands, and one of them waits for its own command first. */
    @Test
    void theMainPartOfACrossingMayWaitForTheCommandOfAnotherIsland() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.pool.start();
            try {
                List<String> steps = new java.util.ArrayList<>();
                fixture.queueMainPart(() -> AsyncIslandPlayerTicks.runFencedMainMutation("mod",
                        () -> steps.add("command of the mod")), 4 << 3);
                fixture.command(fixture.other, () -> steps.add("command of the island"));
                assertFalse(NetherPortalTransfers.holdsNextTick(fixture.server));
                assertEquals(List.of("command of the island", "command of the mod"), steps);
            } finally {
                fixture.pool.stop();
            }
        }
    }

    /** A player who quits in his crossing leaves behind its packets; that waits for all islands, and so for this command. */
    @Test
    void aCommandDuringTheMainPartOfOneCrossingRunsAfterTheOthers() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.pool.start();
            try {
                List<String> steps = new java.util.ArrayList<>();
                var first = fixture.queueMainPart(() -> steps.add("first"), 4 << 3);
                Runnable quit = () -> AsyncIslandPlayerTicks.runFencedMainMutation("quit", () -> steps.add("quit"));
                var disconnect = Class.forName(NetherPortalPlayerAccess.class.getName() + "$DeferredDisconnect")
                        .getDeclaredConstructors()[0];
                disconnect.setAccessible(true);
                @SuppressWarnings("unchecked")
                var disconnects = (List<Object>) field(first.getClass(), "disconnectOrder").get(first);
                disconnects.add(disconnect.newInstance(null, quit));
                fixture.queueMainPart(() -> steps.add("second"), 4 << 3);
                fixture.command(fixture.other, () -> steps.add("command"));
                assertFalse(NetherPortalTransfers.holdsNextTick(fixture.server));
                assertEquals(List.of("first", "second", "command", "quit"), steps);
            } finally {
                fixture.pool.stop();
            }
        }
    }

    /** Neither a sealed region nor a unit that waits inside its tick and lends its island to the fence. */
    @Test
    void nothingKeepsACrossingFromEndingUnderTheWorldFence() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.pool.start();
            var resume = new AtomicBoolean();
            try {
                var ran = new java.util.concurrent.atomic.AtomicInteger();
                fixture.queueMainPart(ran::incrementAndGet, 4 << 3);
                Region region = fixture.runtime.regionizer().regionForChunk(0L);
                synchronized (region.admissionLock) {
                    assertTrue(region.tryBeginDoneSeal(region.domain.epoch));
                }
                CountDownLatch waits = new CountDownLatch(1);
                fixture.unit(fixture.arrival, () -> {
                    waits.countDown();
                    IslandCommands.parkUnitUntil(fixture.runtime, fixture.arrival, resume::get,
                            System.nanoTime() + TimeUnit.SECONDS.toNanos(5), new java.util.concurrent.atomic.LongAdder(),
                            null, false, null, null);
                });
                await(waits);
                assertFalse(NetherPortalTransfers.holdsNextTick(fixture.server));
                assertEquals(1, ran.get());
                assertEquals(1L, fixture.fences());
                region.releaseDoneSeal();
            } finally {
                resume.set(true);
                fixture.pool.stop();
            }
        }
    }

    /** A mount refused at arrival keeps NO_REGION and NULL callback; it must not block unfenced drains or force a fence. */
    @Test
    void aRefusedArrivalCopyDrainsUnfencedWithoutBlockingLaterCrossings() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.pool.start();
            try {
                List<String> steps = new java.util.ArrayList<>();
                var first = fixture.queueMainPart(() -> steps.add("first"), 4 << 3);
                Object transfer = field(NetherPortalPlayerAccess.Reservation.class, "request").get(first);
                TestEntity refused = fixture.newEntity(UUID.randomUUID());
                assertFalse(refused.isRemoved());
                assertEquals(RegionKeyed.NO_REGION, ((RegionKeyed) refused).fabrolia$getRegionKey());
                assertSame(EntityInLevelCallback.NULL, ((EntityLevelCallbackAccessor) refused).fabrolia$getLevelCallback());
                @SuppressWarnings("unchecked")
                var arrivals = (java.util.Map<Entity, Object>) field(fixture.transferType, "arrivals").get(transfer);
                arrivals.put(refused, Boolean.TRUE);
                field(NetherPortalPlayerAccess.Reservation.class, "sourceReferences").set(first, List.of());
                fixture.transferMethod("captureMetadataLocations").invoke(transfer);

                // A live non-NULL callback without a ticking region must still refuse an unfenced drain.
                refused.setLevelCallback(new EntityInLevelCallback() {
                    @Override public void onMove() {}
                    @Override public void onRemove(Entity.RemovalReason reason) {}
                });
                assertFalse((boolean) fixture.transferMethod("addFootprint", List.class, boolean.class)
                        .invoke(transfer, new java.util.ArrayList<>(), false));

                // Back to NULL (refused by PersistentEntitySectionManager.addEntity): unfenced drain completes both crossings.
                refused.setLevelCallback(EntityInLevelCallback.NULL);
                fixture.queueMainPart(() -> steps.add("second"), 4 << 3);
                NetherPortalPlayerAccess.drainMetadata();
                assertEquals(List.of("first", "second"), steps);
                assertEquals(0L, fixture.fences());
            } finally {
                fixture.pool.stop();
            }
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS), "Main did not publish the fence");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    private static final class Fixture implements AutoCloseable {
        final sun.misc.Unsafe unsafe = (sun.misc.Unsafe) field(sun.misc.Unsafe.class, "theUnsafe").get(null);
        final MinecraftServer server;
        final TestLevel level;
        final RegionizedServer runtime;
        final IslandRegistry.PIsland owner;
        final IslandRegistry.PIsland arrival;
        final IslandRegistry.PIsland other;
        final TestEntity entity;
        final Map<ServerLevel, RegionizedServer> levels;
        final Object previousPool = field(RegionScheduler.class, "pool").get(null);
        final Object previousActive = field(RegionScheduler.class, "active").get(null);
        final Object previousFailure = field(RegionScheduler.class, "orphanFatalFailure").get(null);
        final Object previousServer = field(RegionScheduler.class, "server").get(null);
        final Object previousNether = field(NetherPortalTransfers.class, "server").get(null);
        final RegionWorkerPool pool = new RegionWorkerPool(1);
        final long fences = MainFallbackStats.FENCES.count("nether arrival");
        final Class<?> transferType = Class.forName(NetherPortalTransfers.class.getName() + "$Transfer");
        final Class<?> claimsType = Class.forName(NetherPortalTransfers.class.getName() + "$Claims");
        final Class<?> scopeType = Class.forName(NetherPortalTransfers.class.getName() + "$Scope");
        final ThreadLocal<Object> active;

        @SuppressWarnings("unchecked")
        Fixture() throws Exception {
            assertNull(previousPool, "requires no live scheduler generation");
            server = (MinecraftServer) unsafe.allocateInstance(com.axalotl.fabrolia.common.regions.TestDedicatedServer.class);
            field(MinecraftServer.class, "serverThread").set(server, Thread.currentThread());
            field(MinecraftServer.class, "levels").set(server, Map.of());
            field(MinecraftServer.class, "running").set(server, true);
            field(net.minecraft.util.thread.BlockableEventLoop.class, "pendingRunnables").set(server,
                    new java.util.concurrent.ConcurrentLinkedQueue<>());
            field(NetherPortalTransfers.class, "server").set(null, server);
            level = (TestLevel) unsafe.allocateInstance(TestLevel.class);
            field(ServerLevel.class, "server").set(level, server);
            runtime = new RegionizedServer(level, new RegionGrid(3));
            runtime.asyncActive = true;
            runtime.islandRegistry.applyRebuildCells(List.of(
                    new LongArrayList(new long[]{0L}),
                    new LongArrayList(new long[]{4L}),
                    new LongArrayList(new long[]{8L})), 0L);
            owner = runtime.islandRegistry.byCell(0L);
            arrival = runtime.islandRegistry.byCell(4L);
            other = runtime.islandRegistry.byCell(8L);
            owner.level = level;
            arrival.level = level;
            other.level = level;
            Long2ObjectOpenHashMap<EpochDomain> domains = new Long2ObjectOpenHashMap<>();
            domains.put(0L, owner.domain);
            domains.put(4L, arrival.domain);
            domains.put(8L, other.domain);
            field(RegionizedServer.class, "cellDomainSnapshot").set(runtime, domains);
            entity = newEntity(UUID.randomUUID());
            levels = (Map<ServerLevel, RegionizedServer>) field(RegionScheduler.class, "PER_LEVEL").get(null);
            active = (ThreadLocal<Object>) field(NetherPortalTransfers.class, "ACTIVE").get(null);
            levels.put(level, runtime);
            field(RegionScheduler.class, "active").set(null, true);
            field(RegionScheduler.class, "server").set(null, server);
            field(RegionScheduler.class, "pool").set(null, pool);
            field(RegionScheduler.class, "orphanFatalFailure").set(null, null);
        }

        TestEntity newEntity(UUID uuid) throws Exception {
            TestEntity source = (TestEntity) unsafe.allocateInstance(TestEntity.class);
            source.guard = new SyncItemPickup.Guard();
            source.location = BlockPos.ZERO;
            source.regionKey = RegionKeyed.NO_REGION;
            source.setUUID(uuid);
            source.setLevelCallback(EntityInLevelCallback.NULL);
            field(Entity.class, "level").set(source, level);
            field(Entity.class, "passengers").set(source, ImmutableList.of());
            return source;
        }

        /** As {@code Transfer.execute} leaves a crossing that has a part for Main, from chunk 0 to {@code chunkX}. */
        NetherPortalPlayerAccess.Reservation queueMainPart(Runnable step, int chunkX) throws Exception {
            Object transfer = newTransfer();
            var preparation = unsafe.allocateInstance(NetherPortalPreparation.Request.class);
            field(NetherPortalPreparation.Request.class, "chunks").set(preparation, new java.util.LinkedHashSet<>(List.of(
                    new NetherPortalPreparation.ChunkRef(level, 0L),
                    new NetherPortalPreparation.ChunkRef(level, ChunkPos.pack(chunkX, 0)))));
            field(transferType, "preparation").set(transfer, preparation);
            ((java.util.concurrent.atomic.AtomicInteger) field(transferType, "state").get(transfer))
                    .set(field(NetherPortalTransfers.class, "BODY_DONE").getInt(null));
            Class<?> type = NetherPortalPlayerAccess.Reservation.class;
            Constructor<?> constructor = type.getDeclaredConstructor(Entity.class, Object.class);
            constructor.setAccessible(true);
            var reservation = (NetherPortalPlayerAccess.Reservation) constructor.newInstance(entity, transfer);
            field(transferType, "players").set(transfer, reservation);
            reservation.deferMetadata(step);
            field(type, "entered").setBoolean(reservation, true);
            reservation.complete(() -> {});
            return reservation;
        }

        long fences() {
            return MainFallbackStats.FENCES.count("nether arrival") - fences;
        }

        /** A worker holds {@code island} for {@code body}. */
        void unit(IslandRegistry.PIsland island, Runnable body) {
            assertTrue(pool.enqueueUnit(() -> {
                RegionWorkerThread worker = (RegionWorkerThread) Thread.currentThread();
                assertTrue(island.tryClaimAutonomousWork());
                island.noteClaim("unit");
                worker.currentDomain = island.domain;
                try {
                    body.run();
                } finally {
                    worker.currentDomain = null;
                    island.clearClaim();
                    island.unitClaim.set(false);
                }
            }));
        }

        /** A unit of {@code island} waits until Main runs {@code body}, as at a command block. */
        void command(IslandRegistry.PIsland island, Runnable body) {
            unit(island, () -> IslandCommands.routeFencedIslandBody(runtime, island, "command", () -> {
                body.run();
                return true;
            }));
            for (int i = 0; i < 50_000 && !island.waitingOnRoutedCommand; i++)
                java.util.concurrent.locks.LockSupport.parkNanos(100_000L);
        }

        AutoCloseable tryClaims() throws Exception {
            return tryClaims(List.of(new NetherPortalPreparation.ChunkRef(level, 0L)));
        }

        AutoCloseable tryClaims(List<NetherPortalPreparation.ChunkRef> footprint) throws Exception {
            return tryClaims(footprint, false);
        }

        AutoCloseable tryClaims(List<NetherPortalPreparation.ChunkRef> footprint, boolean quiescent) throws Exception {
            Method acquire = claimsType.getDeclaredMethod("tryAcquire", List.class, boolean.class);
            acquire.setAccessible(true);
            return (AutoCloseable) acquire.invoke(null, footprint, quiescent);
        }

        Claim acquire() throws Exception {
            return attach(tryClaims());
        }

        Object newTransfer() throws Exception {
            Constructor<?> transferConstructor = transferType.getDeclaredConstructor(
                    Entity.class, ServerLevel.class, EpochDomain.class, long.class);
            transferConstructor.setAccessible(true);
            return transferConstructor.newInstance(entity, level, owner.domain, 0L);
        }

        /** As {@code submit}: {@code root} had {@code cooldown} left when its crossing started a new one. */
        Object waitInPortal(TestEntity root, int cooldown) throws Exception {
            root.setPortalCooldown(cooldown);
            Object transfer = newTransfer();
            assertTrue((boolean) transferMethod("captureTree", Entity.class).invoke(transfer, root));
            root.setPortalCooldown();
            assertEquals(300, root.getPortalCooldown());
            return transfer;
        }

        Method transferMethod(String name, Class<?>... parameters) throws ReflectiveOperationException {
            Method method = transferType.getDeclaredMethod(name, parameters);
            method.setAccessible(true);
            return method;
        }

        Claim attach(AutoCloseable claims) throws Exception {
            assertNotNull(claims);
            Object transfer = newTransfer();
            NetherPortalPlayerAccess.Reservation reservation = NetherPortalPlayerAccess.reserve(entity, transfer);
            assertNotNull(reservation);
            field(transferType, "players").set(transfer, reservation);
            Constructor<?> scopeConstructor = scopeType.getDeclaredConstructor(transferType, claimsType);
            scopeConstructor.setAccessible(true);
            assertNull(active.get());
            active.set(scopeConstructor.newInstance(transfer, claims));
            return new Claim(claims, reservation);
        }

        final class Claim implements AutoCloseable {
            final AutoCloseable claims;
            final NetherPortalPlayerAccess.Reservation reservation;
            Claim(AutoCloseable claims, NetherPortalPlayerAccess.Reservation reservation) {
                this.claims = claims;
                this.reservation = reservation;
            }
            @Override public void close() throws Exception {
                try {
                    reservation.releaseExecution();
                    reservation.cancel(null);
                } finally {
                    active.remove();
                    claims.close();
                }
            }
        }

        @Override public void close() throws Exception {
            levels.remove(level, runtime);
            field(RegionScheduler.class, "pool").set(null, previousPool);
            field(RegionScheduler.class, "active").set(null, previousActive);
            field(RegionScheduler.class, "orphanFatalFailure").set(null, previousFailure);
            field(RegionScheduler.class, "server").set(null, previousServer);
            field(NetherPortalTransfers.class, "server").set(null, previousNether);
            ((java.util.Collection<?>) field(NetherPortalPlayerAccess.class, "METADATA").get(null)).clear();
        }
    }

    private static final class TestEntity extends ItemEntity
            implements SyncItemPickup.Guarded, ParallelProcessor.TickGuard, RegionKeyed, EntityLevelCallbackAccessor {
        Runnable beforeSecondPositionRead;
        RuntimeException levelFailure;
        @Override public Level level() {
            if (levelFailure != null) throw levelFailure;
            return super.level();
        }
        BlockPos location;
        int positionReads;
        SyncItemPickup.Guard guard;
        volatile boolean pending;
        long regionKey;
        EntityInLevelCallback levelCallback;
        @Override public SyncItemPickup.Guard fabrolia$consumptionGuard() { return guard; }
        @Override public Vec3 position() { return Vec3.atLowerCornerOf(location); }
        @Override public Vec3 getDeltaMovement() { return Vec3.ZERO; }
        @Override public Pose getPose() { return Pose.STANDING; }
        @Override public boolean fabrolia$isPortalPending() { return pending; }
        @Override public void fabrolia$setPortalPending(boolean value) { pending = value; }
        @Override public EntityTickLease fabrolia$tickLease() { throw new AssertionError("not ticking"); }
        @Override public byte fabrolia$getSyncCache() { return 0; }
        @Override public void fabrolia$setSyncCache(byte value) {}
        @Override public long fabrolia$getRegionKey() { return regionKey; }
        @Override public void fabrolia$setRegionKey(long key) { regionKey = key; }
        @Override public boolean fabrolia$tryMarkRegionTick(long token) { return false; }
        @Override public boolean fabrolia$carryRegionTickMark(long expectedFrom, long newToken) { return false; }
        @Override public EntityInLevelCallback fabrolia$getLevelCallback() { return levelCallback; }
        @Override public void setLevelCallback(EntityInLevelCallback callback) {
            levelCallback = callback;
            super.setLevelCallback(callback);
        }
        private TestEntity() { super(null, 0, 0, 0, null); }
        @Override public BlockPos blockPosition() {
            if (++positionReads == 2 && beforeSecondPositionRead != null) beforeSecondPositionRead.run();
            return location;
        }
    }

    private static final class TestLevel extends ServerLevel {
        private TestLevel() { super(null, null, null, null, null, null, null, false); }
        @Override public ResourceKey<Level> dimension() { return Level.OVERWORLD; }
    }
}
