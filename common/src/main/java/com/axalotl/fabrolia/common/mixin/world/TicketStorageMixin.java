package com.axalotl.fabrolia.common.mixin.world;

import com.axalotl.fabrolia.common.mixin.server.DistanceManagerAccessor;
import com.axalotl.fabrolia.common.mixin.server.TicketAccessor;
import com.axalotl.fabrolia.common.regions.ClockTrace;
import com.axalotl.fabrolia.common.regions.CompletedSimulationView;
import com.axalotl.fabrolia.common.regions.IslandClock;
import com.axalotl.fabrolia.common.regions.IslandRegistry;
import com.axalotl.fabrolia.common.regions.LevelAccess;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.RegionizedServer;
import com.axalotl.fabrolia.common.utils.IslandTicketSteps;
import com.axalotl.fabrolia.common.utils.PearlTicketHold;
import com.axalotl.fabrolia.common.utils.PearlTrace;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.Ticket;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.TicketStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Lets chunk tickets age on the clock that renews them. Vanilla decrements once per Main tick, but a loader's ticket
 * is renewed at its island's cadence: while the owner island is behind the wall clock, its tickets lose one step per
 * island tick, so a stall freezes expiry exactly as long as renewal. An island that has not advanced for
 * {@link #STALL_GRACE_CAP_TICKS} wall ticks is stuck, not lagging, and its tickets expire on wall time again.
 * Also holds a burned-down ender pearl ticket while its chunk hosts a live pearl, and feeds the pearl trace.
 */
@Mixin(TicketStorage.class)
public abstract class TicketStorageMixin {

    @Unique
    private static final long STALL_GRACE_CAP_TICKS = 6000;

    /** Consecutive purge passes a pearl ticket was held at zero, by chunk. The purge runs on Main only. */
    @Unique
    private final Long2IntOpenHashMap fabrolia$pearlHoldCounts =
            new Long2IntOpenHashMap();

    /** Diagnosis for the first hold: is the holder not ticking, or is the owner island far behind? Must never throw. */
    @Unique
    private String fabrolia$pearlProbe(ChunkMap chunkMap,
                                       ServerLevel lvl, long chunkPos) {
        try {
            StringBuilder sb = new StringBuilder();
            try {
                var dm = ((DistanceManagerAccessor)
                        chunkMap.getDistanceManager()).fabrolia$simulationChunkTracker();
                int simLevel = dm instanceof CompletedSimulationView cv
                        ? cv.fabrolia$completedLevel(chunkPos) : -999;
                sb.append("simLevel=").append(simLevel & 0xFF);
            } catch (Throwable t) {
                sb.append("simLevel=?");
            }
            try {
                var holder = lvl.getChunkSource().getVisibleChunkIfPresent(chunkPos);
                sb.append(" holder=").append(holder == null ? "null"
                        : (holder.getTickingChunk() != null ? "ticking" : "nonTicking"));
            } catch (Throwable t) {
                sb.append(" holder=?");
            }
            try {
                RegionizedServer rs = RegionScheduler.forLevel(lvl);
                if (rs == null) {
                    sb.append(" island=none(regions-off?)");
                } else {
                    IslandRegistry.PIsland owner = rs.islandOwnerOfChunk(chunkPos);
                    if (owner == null) {
                        sb.append(" island=none");
                    } else {
                        long wall = IslandClock.wallTime(lvl);
                        sb.append(" island=#").append(owner.id)
                                .append(" behind=").append(wall - owner.logicalTick);
                    }
                }
            } catch (Throwable t) {
                sb.append(" island=?");
            }
            return sb.toString();
        } catch (Throwable t) {
            return "probe-failed";
        }
    }

    @Inject(method = "canTicketExpire", at = @At("RETURN"), cancellable = true)
    private void fabrolia$stallGrace(ChunkMap chunkMap, Ticket ticket, long chunkPos,
                                     CallbackInfoReturnable<Boolean> cir) {
        if (!cir.getReturnValueZ()) {
            return;
        }
        // A ticket that asks for a full chunk ages only once that chunk has loaded, as in vanilla
        // (IslandTicketSteps.waitsForLoad; C2ME reports a loading holder ready between two steps).
        if (IslandTicketSteps.waitsForLoad(ticket.getType().doesLoad(),
                ticket.getType().canExpireIfUnloaded(), ticket.getTicketLevel(),
                ChunkLevel.byStatus(FullChunkStatus.FULL))) {
            ChunkHolder holder = chunkMap.getUpdatingChunkIfPresent(chunkPos);
            if (holder != null && !holder.getFullChunkFuture().isDone()) {
                if (ClockTrace.ENABLED
                        && chunkMap instanceof LevelAccess access) {
                    ClockTrace.ticketAwaitsLoad(access.fabrolia$level(),
                            ticket.getType(), chunkPos);
                }
                cir.setReturnValue(false);
                return;
            }
        }
        boolean pearl = ticket.getType() == TicketType.ENDER_PEARL;
        long ticksLeft = pearl ? ((TicketAccessor) ticket).fabrolia$getTicksLeft() : 0;
        boolean suppress = false;
        LevelAccess la =
                chunkMap instanceof LevelAccess l ? l : null;
        // Vanilla renews a pearl's ticket every 39 ticks and expires it after 41 purges. Here the renewal reaches Main
        // from a worker and can land one purge late: the chunk would stop ticking, the pearl freeze and never renew
        // again. So a burned-down ticket whose chunk hosts a live pearl is held, up to PearlTicketHold.HOLD_BUDGET.
        if (pearl && la != null && ticksLeft <= 0 && RegionScheduler.isActive()) {
            if (PearlTrace.hasLivePearlInChunk(la.fabrolia$level(), chunkPos)) {
                int held = fabrolia$pearlHoldCounts.get(chunkPos);
                if (PearlTicketHold.shouldHold(
                        true, ticksLeft, true, held)) {
                    fabrolia$pearlHoldCounts.put(chunkPos, held + 1);
                    cir.setReturnValue(false);
                    if (held == 0) {
                        PearlTrace.holdEngaged(la.fabrolia$level(), chunkPos,
                                fabrolia$pearlProbe(chunkMap, la.fabrolia$level(), chunkPos));
                    }
                    return;
                }
                fabrolia$pearlHoldCounts.remove(chunkPos);
                PearlTrace.holdReleased(la.fabrolia$level(), chunkPos, held);
            }
        } else if (pearl && ticksLeft > 0) {
            int held = fabrolia$pearlHoldCounts.remove(chunkPos); // renewed
            if (held > 0 && la != null) {
                PearlTrace.holdHealed(la.fabrolia$level(), chunkPos, held);
            }
        }
        // Every break means that vanilla's expiry proceeds.
        do {
            if (la == null) {
                break;
            }
            RegionizedServer rs = RegionScheduler.forLevel(la.fabrolia$level());
            if (rs == null || !rs.asyncActive) {
                break;
            }
            IslandRegistry.PIsland owner = rs.islandOwnerOfChunk(chunkPos);
            if (owner == null) {
                break;
            }
            long wall = IslandClock.wallTime(la.fabrolia$level());
            // Kept current on every pass, also while caught up, so a later pass never counts from a stale baseline.
            if (owner.purgeSeenWall != wall) {
                long l = owner.logicalTick;
                owner.purgeSteps = IslandTicketSteps.steps(
                        owner.purgeSeenWall, owner.purgeSeenL, wall, l);
                if (owner.purgeSteps > 0L) owner.purgeLastAdvanceWall = wall;
                owner.purgeSeenL = l;
                owner.purgeSeenWall = wall;
            }
            long behind = wall - owner.logicalTick;
            if (behind <= 0 || wall - owner.purgeLastAdvanceWall >= STALL_GRACE_CAP_TICKS) {
                break; // caught up, or stuck beyond the bound
            }
            // One step per island tick. Islands and Main are not in phase: one pass can see 0 island ticks and the
            // next 2, so the second one is taken off here.
            if (owner.purgeSteps == 0L) {
                suppress = true;
            } else if (owner.purgeSteps > 1L && ticket.getType().hasTimeout()) {
                TicketAccessor acc = (TicketAccessor) (Object) ticket;
                acc.fabrolia$setTicksLeft(Math.max(0L, acc.fabrolia$getTicksLeft() - (owner.purgeSteps - 1L)));
            }
        } while (false);
        if (suppress) {
            cir.setReturnValue(false);
        } else if (pearl && ticksLeft <= 0 && la != null) {
            fabrolia$pearlHoldCounts.remove(chunkPos);
            PearlTrace.expired(la.fabrolia$level(), chunkPos); // reports only a chunk that still hosts a live pearl
        }
    }
}
