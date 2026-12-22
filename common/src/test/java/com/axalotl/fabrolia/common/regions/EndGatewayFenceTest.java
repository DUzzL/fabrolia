package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.google.common.collect.ImmutableList;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.PortalProcessor;
import net.minecraft.world.entity.animal.pig.Pig;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Portal;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import com.axalotl.fabrolia.common.testsupport.TestSources;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.unsafe;

/**
 * A non-player using an End gateway must leave the worker lane: vanilla's
 * handlePortal can load distant chunks and build the exit gateway outside the
 * island, and every gateway teleport moves the entity into another domain.
 */
final class EndGatewayFenceTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void nonPlayerGatewayProcessRequiresTheGlobalFence() throws Exception {
        Entity idle = entity(Pig.class, null);
        assertFalse(ParallelProcessor.usesDistantPortal(idle));

        Entity nether = entity(Pig.class, (Portal) Blocks.NETHER_PORTAL);
        assertFalse(ParallelProcessor.usesDistantPortal(nether),
                "Nether portals keep their worker-side NetherPortalTransfers path");

        Entity gateway = entity(Pig.class, (Portal) Blocks.END_GATEWAY);
        assertTrue(ParallelProcessor.usesDistantPortal(gateway));

        assertFalse(ParallelProcessor.usesDistantPortal(entity(Pig.class, (Portal) Blocks.END_PORTAL)),
                "an End portal has a fixed destination");
        Portal modded = (level, moving, entry) -> null;
        assertTrue(ParallelProcessor.usesDistantPortal(entity(Pig.class, modded)),
                "the portal of a mod can build its exit in another level");

        Entity player = entity(ServerPlayer.class, (Portal) Blocks.END_GATEWAY);
        assertFalse(ParallelProcessor.usesDistantPortal(player),
                "players defer the gateway lookup through their listener Main FIFO");
    }

    @Test
    void gatewayPassengerFencesTheWholeTree() throws Exception {
        Entity root = entity(Pig.class, null);
        Entity middle = entity(Pig.class, null);
        Entity rider = entity(Pig.class, (Portal) Blocks.END_GATEWAY);
        passengers(root, middle);
        passengers(middle, rider);
        assertTrue(ParallelProcessor.usesDistantPortal(root));
        passengers(middle);
        assertFalse(ParallelProcessor.usesDistantPortal(root));
    }

    @Test
    void entityTickRoutesGatewayUseBeforeTheWorkerBody() throws Exception {
        String text = TestSources.fabroliaSource("common/regions/RegionizedServer.java");
        int tnt = text.indexOf("TntExplosionFootprint.requiresGlobalFence(this, region, tnt)");
        int gateway = text.indexOf("ParallelProcessor.usesDistantPortal(e)", tnt);
        int fenced = text.indexOf("RegionScheduler.queueMainSyncFencedTick(e,", gateway);
        int plainMain = text.indexOf("ParallelProcessor.requiresMainThread(e)", gateway);
        int workerBody = text.indexOf("ParallelProcessor.tickEntity(lvl, e, true)", gateway);
        assertTrue(tnt >= 0 && gateway > tnt && fenced > gateway
                        && plainMain > fenced && workerBody > plainMain,
                "gateway use must take the globally fenced MAIN_SYNC lane before the worker tick");
    }

    private static Entity entity(Class<? extends Entity> type, Portal portal) throws Exception {
        Entity entity = (Entity) unsafe().allocateInstance(type);
        passengers(entity);
        entity.portalProcess = portal == null ? null : new PortalProcessor(portal, BlockPos.ZERO);
        return entity;
    }

    private static void passengers(Entity root, Entity... passengers) throws Exception {
        Field field = Entity.class.getDeclaredField("passengers");
        field.setAccessible(true);
        field.set(root, ImmutableList.copyOf(passengers));
    }
}
