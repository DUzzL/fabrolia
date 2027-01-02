package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.mixin.world.ServerLevelMixin;
import com.axalotl.fabrolia.common.testsupport.TestAsm;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.border.BorderStatus;
import net.minecraft.world.level.border.WorldBorder;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The tick that ends a timed world-border move replaces the border's extent and empties Lithium's
 * {@code WorldBorderPositionListenerMulti} map, so it must take the all-island fence while stationary
 * and mid-move ticks stay fence-free.
 */
@Isolated
final class WorldBorderTickFenceTest {

    @BeforeAll
    static void bootstrapMinecraft() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void onlyTheFinalTickOfABorderMoveWaitsForRunningIslands() throws Exception {
        try (var f = new RegionPreparationRoutedCommandTest.Fixture()) {
            f.pool.start();
            WorldBorder border = new WorldBorder();
            border.setSize(80.0);

            // Stationary border runs immediately even while an island holds its claim.
            assertTrue(f.island.unitClaim.compareAndSet(false, true));
            try {
                AtomicBoolean ran = new AtomicBoolean();
                RegionScheduler.admitWorldBorderTick(border, () -> {
                    assertFalse(IslandCommands.fenceWindowHeld(), "stationary tick must not take a fence");
                    border.tick();
                    ran.set(true);
                });
                assertTrue(ran.get());

                // First tick of a 2-tick shrink (lerpTime == 2): still moving, must not take a fence.
                border.lerpSizeBetween(80.0, 20.0, 2L, 0L);
                assertEquals(BorderStatus.SHRINKING, border.getStatus());
                assertEquals(2L, border.getLerpTime());
                ran.set(false);
                RegionScheduler.admitWorldBorderTick(border, () -> {
                    assertFalse(IslandCommands.fenceWindowHeld(), "mid-move tick must not take a fence");
                    border.tick();
                    ran.set(true);
                });
                assertTrue(ran.get());
                assertEquals(1L, border.getLerpTime());
                assertEquals(BorderStatus.SHRINKING, border.getStatus());
            } finally {
                f.island.unitClaim.set(false);
            }

            // Final tick of the shrink (lerpTime == 1): must wait for the busy island to release its claim.
            assertTrue(f.island.unitClaim.compareAndSet(false, true));
            AtomicBoolean islandReleased = new AtomicBoolean();
            AtomicBoolean ranWhileBusy = new AtomicBoolean();
            AtomicBoolean sawFence = new AtomicBoolean();
            CountDownLatch releaseScheduled = new CountDownLatch(1);
            Thread releaser = new Thread(() -> {
                releaseScheduled.countDown();
                try {
                    Thread.sleep(80);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                } finally {
                    islandReleased.set(true);
                    f.island.unitClaim.set(false);
                }
            });
            releaser.start();
            assertTrue(releaseScheduled.await(2, TimeUnit.SECONDS));
            try {
                RegionScheduler.admitWorldBorderTick(border, () -> {
                    if (!islandReleased.get()) ranWhileBusy.set(true);
                    sawFence.set(IslandCommands.fenceWindowHeld());
                    border.tick();
                });
            } finally {
                releaser.join();
                f.island.unitClaim.set(false);
            }
            assertFalse(ranWhileBusy.get(), "final border-move tick must wait for the busy island");
            assertTrue(sawFence.get(), "final border-move tick must run under the all-island fence");
            assertEquals(BorderStatus.STATIONARY, border.getStatus());
            assertEquals(20.0, border.getSize());
        }
    }

    @Test
    void serverLevelMixinDelegatesWorldBorderTickToAdmitWorldBorderTick() throws Exception {
        ClassNode mixin = TestAsm.readClass(ServerLevelMixin.class);
        MethodNode hook = TestAsm.uniqueMethod(mixin, "fabrolia$admitWorldBorderTick");
        assertTrue(TestAsm.hasCall(hook,
                "com/axalotl/fabrolia/common/regions/RegionScheduler",
                "admitWorldBorderTick",
                "(Lnet/minecraft/world/level/border/WorldBorder;Ljava/lang/Runnable;)V"));
    }
}
