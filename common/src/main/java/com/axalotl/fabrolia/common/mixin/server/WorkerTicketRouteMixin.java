package com.axalotl.fabrolia.common.mixin.server;

import com.axalotl.fabrolia.common.regions.FailStops;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.RegionalPlayerEntityTicksV2;
import com.axalotl.fabrolia.common.regions.TicketsOnTheWay;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.Ticket;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

import java.util.concurrent.CompletableFuture;

/**
 * Routes off-Main ticket mutations to the Main-only queue so worker writes do not race Main's
 * {@code TicketStorage} iteration/rehash. Region workers must never poll that queue: the wrapper would
 * publish itself again forever. Re-invocation runs inline on Main; {@link TicketsOnTheWay}
 * preserves per-ticket ordering between deferred worker operations and Main's own calls.
 */
@Mixin(ServerChunkCache.class)
public abstract class WorkerTicketRouteMixin {

    @Shadow @Final private ServerLevel level;

    @Unique private final TicketsOnTheWay fabrolia$onTheWay = new TicketsOnTheWay();

    @WrapMethod(method = "addTicketWithRadius")
    private void fabrolia$routeWorkerRadiusTicketToMain(TicketType type, ChunkPos pos,
                                                        int radius, Operation<Void> original) {
        var ticket = fabrolia$ticketKey(type, pos, radius);
        if (RegionalPlayerEntityTicksV2.isPhysicalServerThread(
                this.level.getServer())) {
            this.fabrolia$onTheWay.settle(ticket);
            original.call(type, pos, radius);
            return;
        }
        ServerChunkCache self = (ServerChunkCache) (Object) this;
        RegionScheduler.enqueueGlobalMainOnly(this.fabrolia$onTheWay.handOver(ticket,
                () -> self.addTicketWithRadius(type, pos, radius)));
    }

    @WrapMethod(method = "addTicket")
    private void fabrolia$routeWorkerTicketToMain(Ticket ticket, ChunkPos pos,
                                                  Operation<Void> original) {
        var key = new TicketsOnTheWay.Key(ticket.getType(), pos.pack(), ticket.getTicketLevel());
        if (RegionalPlayerEntityTicksV2.isPhysicalServerThread(
                this.level.getServer())) {
            this.fabrolia$onTheWay.settle(key);
            original.call(ticket, pos);
            return;
        }
        ServerChunkCache self = (ServerChunkCache) (Object) this;
        RegionScheduler.enqueueGlobalMainOnly(this.fabrolia$onTheWay.handOver(key, () -> self.addTicket(ticket, pos)));
    }

    /** Ordered behind any pending worker ops for the same ticket ({@link TicketsOnTheWay}). */
    @WrapMethod(method = "removeTicketWithRadius")
    private void fabrolia$routeWorkerRadiusRemovalToMain(TicketType type, ChunkPos pos,
                                                         int radius, Operation<Void> original) {
        var ticket = fabrolia$ticketKey(type, pos, radius);
        if (RegionalPlayerEntityTicksV2.isPhysicalServerThread(this.level.getServer())) {
            this.fabrolia$onTheWay.settle(ticket);
            original.call(type, pos, radius);
            return;
        }
        ServerChunkCache self = (ServerChunkCache) (Object) this;
        RegionScheduler.enqueueGlobalMainOnly(this.fabrolia$onTheWay.handOver(ticket,
                () -> self.removeTicketWithRadius(type, pos, radius)));
    }

    /** Routes both ticket creation and its chunk load to Main together (the load needs the holder its ticket creates),
     *  completing the returned future from Main. */
    @WrapMethod(method = "addTicketAndLoadWithRadius")
    private CompletableFuture<?> fabrolia$routeWorkerTicketLoadToMain(
            TicketType type, ChunkPos pos, int radius, Operation<CompletableFuture<?>> original) {
        if (RegionalPlayerEntityTicksV2.isPhysicalServerThread(this.level.getServer())
                || !type.doesLoad() || type.canExpireIfUnloaded()) { // vanilla refuses these types
            return original.call(type, pos, radius);
        }
        ServerChunkCache self = (ServerChunkCache) (Object) this;
        CompletableFuture<Object> loaded = new CompletableFuture<>();
        RegionScheduler.enqueueGlobalMainOnly(this.fabrolia$onTheWay.handOver(fabrolia$ticketKey(type, pos, radius), () -> {
            try {
                self.addTicketAndLoadWithRadius(type, pos, radius).whenComplete((result, failure) -> {
                    if (failure == null) {
                        loaded.complete(result);
                    } else {
                        loaded.completeExceptionally(failure);
                    }
                });
            } catch (Throwable thrown) {
                Throwable failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
                loaded.completeExceptionally(failure);
                FailStops.<RuntimeException>rethrow(failure);
            }
        }));
        return loaded;
    }

    @Unique
    private static TicketsOnTheWay.Key fabrolia$ticketKey(TicketType type, ChunkPos pos, int radius) {
        return new TicketsOnTheWay.Key(type, pos.pack(), ChunkLevel.byStatus(FullChunkStatus.FULL) - radius);
    }
}
