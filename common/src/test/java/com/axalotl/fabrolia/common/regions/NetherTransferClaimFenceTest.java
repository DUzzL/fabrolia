package com.axalotl.fabrolia.common.regions;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.lang.reflect.Method;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.allocate;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.field;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.set;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Main takes a Nether transfer's claims itself; code that runs there may still ask for the all-island fence. */
@Isolated
final class NetherTransferClaimFenceTest {

    @BeforeAll
    static void bootstrapMinecraft() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    @Test
    void aFenceInsideATransferDoesNotWaitForTheTransfersOwnClaims() throws Exception {
        try (var f = new RegionPreparationRoutedCommandTest.Fixture()) {
            var cells = new Long2ObjectOpenHashMap<EpochDomain>();
            cells.put(0L, f.island.domain);
            set(RegionizedServer.class, f.runtime, "cellDomainSnapshot", cells);
            f.pool.start();
            var footprint = List.of(new NetherPortalPreparation.ChunkRef(f.level, ChunkPos.pack(0, 0)));
            var done = new CountDownLatch(1);
            var watchdog = new Thread(() -> {
                try {
                    if (!done.await(3, TimeUnit.SECONDS)) {
                        f.pool.publishFatalFailure(new AssertionError("the fence waited for Main's own claim"));
                    }
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            });
            watchdog.start();
            try (var claims = tryAcquire(footprint)) {
                assertTrue(f.island.unitClaim.get());
                assertTrue(IslandCommands.quiesceAllExcept(null, TimeUnit.SECONDS.toNanos(1)));
                IslandCommands.releaseAllExcept();
                assertTrue(f.island.unitClaim.get(), "the fence gave away the transfer's claim");
            } finally {
                done.countDown();
                watchdog.join();
            }
            assertFalse(f.island.unitClaim.get());
            assertFalse(IslandCommands.mainHoldsAnyClaim());
        }
    }

    @Test
    void aBusySecondIslandReturnsTheFirstClaimAndItsMainEntry() throws Exception {
        try (var f = new RegionPreparationRoutedCommandTest.Fixture(TestLevel.class, 1, new long[]{3L})) {
            var second = f.extra.getFirst();
            assertTrue(f.island.id < second.id, "the busy island must sort last");
            var cells = new Long2ObjectOpenHashMap<EpochDomain>();
            cells.put(0L, f.island.domain);
            cells.put(3L, second.domain);
            set(RegionizedServer.class, f.runtime, "cellDomainSnapshot", cells);
            f.pool.start();
            var footprint = List.of(new NetherPortalPreparation.ChunkRef(f.level, 0L),
                    new NetherPortalPreparation.ChunkRef(f.level, ChunkPos.pack(12, 0)));
            assertTrue(second.tryClaimAutonomousWork());
            try {
                assertNull(tryAcquire(footprint));
                assertTrue(second.unitClaim.get(), "the other claimant still owns its island");
                assertFalse(f.island.unitClaim.get());
                assertFalse(IslandCommands.mainHoldsAnyClaim());
            } finally {
                second.unitClaim.set(false);
            }
            try (var claims = tryAcquire(footprint)) {
                assertTrue(IslandCommands.mainHolds(f.island));
                assertTrue(IslandCommands.mainHolds(second));
            }
            assertFalse(IslandCommands.mainHoldsAnyClaim());
        }
    }

    @Test
    void aThrowingTailReleasesTheMainEntryAndThePhysicalClaim() throws Exception {
        Object previous = field(NetherPortalTransfers.class, "server").get(null);
        try (var f = new RegionPreparationRoutedCommandTest.Fixture()) {
            set(NetherPortalTransfers.class, null, "server", f.server);
            var cells = new Long2ObjectOpenHashMap<EpochDomain>();
            cells.put(0L, f.island.domain);
            set(RegionizedServer.class, f.runtime, "cellDomainSnapshot", cells);
            f.pool.start();
            var transferType = Class.forName(NetherPortalTransfers.class.getName() + "$Transfer");
            var constructor = transferType.getDeclaredConstructor(Entity.class, ServerLevel.class,
                    EpochDomain.class, long.class);
            constructor.setAccessible(true);
            Object transfer = constructor.newInstance(allocate(ItemEntity.class), f.level, null, 0L);
            var preparation = allocate(NetherPortalPreparation.Request.class);
            set(NetherPortalPreparation.Request.class, preparation, "chunks",
                    new LinkedHashSet<>(List.of(new NetherPortalPreparation.ChunkRef(f.level, 0L))));
            set(transferType, transfer, "preparation", preparation);
            ((java.util.concurrent.atomic.AtomicInteger) field(transferType, "state").get(transfer))
                    .set(field(NetherPortalTransfers.class, "BODY_DONE").getInt(null));

            var broken = new IllegalStateException("listener failed");
            assertSame(broken, assertThrows(IllegalStateException.class, () ->
                    NetherPortalTransfers.tryRunPlayerMetadata(transfer, () -> {
                        assertTrue(IslandCommands.mainHolds(f.island));
                        assertNotNull(NetherPortalTransfers.currentTransfer());
                    }, () -> {
                        // The triggers of the dimension change run here. They may start another crossing.
                        assertTrue(IslandCommands.mainHolds(f.island));
                        assertNull(NetherPortalTransfers.currentTransfer());
                        throw broken;
                    })));
            assertFalse(f.island.unitClaim.get());
            assertFalse(IslandCommands.mainHoldsAnyClaim());
            assertNull(NetherPortalTransfers.currentTransfer());
        } finally {
            set(NetherPortalTransfers.class, null, "server", previous);
        }
    }

    private static AutoCloseable tryAcquire(List<NetherPortalPreparation.ChunkRef> footprint) throws Exception {
        Method method = Class.forName(NetherPortalTransfers.class.getName() + "$Claims")
                .getDeclaredMethod("tryAcquire", List.class, boolean.class);
        method.setAccessible(true);
        return (AutoCloseable) method.invoke(null, footprint, false);
    }

    private static final class TestLevel extends ServerLevel {
        private TestLevel() { super(null, null, null, null, null, null, null, false); }
        @Override public ResourceKey<Level> dimension() { return Level.OVERWORLD; }
    }
}
