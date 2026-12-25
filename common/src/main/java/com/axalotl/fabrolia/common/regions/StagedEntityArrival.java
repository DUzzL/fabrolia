package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.utils.DragonEntityIds;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.level.ChunkPos;
import org.slf4j.LoggerFactory;

import java.util.concurrent.atomic.AtomicLong;

/** Shared destination body for a live staged arrival and its saved recovery. */
public final class StagedEntityArrival {
    private static final AtomicLong DEAD_ARRIVAL_LOG_NANOS = new AtomicLong();
    private StagedEntityArrival() {}

    public static void publish(ServerLevel self, long chunkKey, Entity entity) {
        // Place vanilla's PORTAL ticket on publication (main-confined) so the destination stays loaded.
        Runnable sustain = () -> self.getChunkSource().addTicketWithRadius(
                TicketType.PORTAL, new ChunkPos(ChunkPos.getX(chunkKey), ChunkPos.getZ(chunkKey)), 3);
        if (RegionalPlayerEntityTicksV2.isPhysicalServerThread(self.getServer())) sustain.run();
        else RegionScheduler.enqueueGlobalMainOnly(sustain);
        // Post-teleport continuations (e.g., ItemEntity.mergeWithNeighbours) can discard the copy before publication.
        if (entity.isRemoved()) {
            long now = System.nanoTime();
            long last = DEAD_ARRIVAL_LOG_NANOS.get();
            if (now - last > 300_000_000_000L && DEAD_ARRIVAL_LOG_NANOS.compareAndSet(last, now)) {
                LoggerFactory.getLogger("Fabrolia-XDim").warn(
                        "Dropped a cross-dimension arrival that was removed ({}) between "
                                + "staging and publication: {} into {}. The entity died in the "
                                + "window where it belongs to no level; it is NOT inserted. "
                                + "Throttled to one line per 5 min.",
                        entity.getRemovalReason(), entity.getType().toString(), self.dimension().identifier());
            }
            return;
        }
        if (entity instanceof EnderDragon dragon) DragonEntityIds.assignUnpublished(self, dragon);
        else entity.setId(self.getNextEntityId());
        self.addDuringTeleport(entity);
    }
}
