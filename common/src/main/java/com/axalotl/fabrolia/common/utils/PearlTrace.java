package com.axalotl.fabrolia.common.utils;

import com.axalotl.fabrolia.common.mixin.world.ServerLevelEntityManagerAccessor;
import com.axalotl.fabrolia.common.parallelised.utils.LoadedPearlIndexAccess;
import com.axalotl.fabrolia.common.parallelised.utils.TickingChunksAccess;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownEnderpearl;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.entity.EntitySection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Finds live ender pearls and logs tickets that end too early: only with a live pearl in the chunk, at most
 * {@value #BURST} lines, then {@value #PER_SECOND} per second. Holds and heals are summed up every 5 minutes.
 */
public final class PearlTrace {

    private static final Logger LOG = LoggerFactory.getLogger("Fabrolia-PearlTicket");

    private static final int BURST = 40;
    private static final int PER_SECOND = 5;
    private static final int MAX_LISTED = 3;

    private static final AtomicInteger EMITTED = new AtomicInteger();
    private static final AtomicLong WINDOW_START = new AtomicLong();
    private static final AtomicInteger IN_WINDOW = new AtomicInteger();
    private static final LongAdder SUPPRESSED = new LongAdder();

    private PearlTrace() {}

    private static boolean allow() {
        if (EMITTED.incrementAndGet() <= BURST) return true;
        long now = System.nanoTime();
        long start = WINDOW_START.get();
        if (now - start > 1_000_000_000L && WINDOW_START.compareAndSet(start, now)) IN_WINDOW.set(0);
        if (IN_WINDOW.incrementAndGet() <= PER_SECOND) return true;
        SUPPRESSED.increment();
        return false;
    }

    private static void emit(Supplier<String> line) {
        long suppressed = SUPPRESSED.sumThenReset();
        if (allow()) LOG.info("[pearl-ticket] {}{}", line.get(), suppressed > 0 ? " (+" + suppressed + " suppressed)" : "");
    }

    private static final Predicate<EntitySection<?>> HAS_LIVE_PEARL = PearlTrace::hasLivePearl;

    private static boolean hasLivePearl(EntitySection<?> section) {
        for (Object ea : ((PearlSectionScan.Section) section).fabrolia$entities()) {
            if (ea instanceof ThrownEnderpearl pearl && !pearl.isRemoved()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Liveness authority for {@link PearlTicketHold}. Scans section storage including HIDDEN
     * sections (needed across C2ME unload/restore transitions) and falls back to the loaded-pearl
     * index on a weak-list miss; probe failures propagate unchanged.
     */
    public static boolean hasLivePearlInChunk(ServerLevel level, long packedChunkPos) {
        var em = ((ServerLevelEntityManagerAccessor) level).fabrolia$entityManager();
        var storage = ((TickingChunksAccess) em).fabrolia$sectionStorage();
        if (((PearlSectionScan.Storage) storage).fabrolia$anySectionInChunk(packedChunkPos, HAS_LIVE_PEARL)) {
            return true;
        }
        return ((LoadedPearlIndexAccess) em).fabrolia$hasLoadedPearlInChunk(packedChunkPos);
    }

    /** Formats live pearls in the chunk, or "" when none. Never throws. */
    public static String livePearlsInChunk(ServerLevel level, long packedChunkPos) {
        try {
            var em = ((ServerLevelEntityManagerAccessor) level).fabrolia$entityManager();
            var storage = ((TickingChunksAccess) em).fabrolia$sectionStorage();
            var scan = (PearlSectionScan.Storage) storage;
            // Fast path: capture-free check avoids allocation when no live pearl is present.
            if (!scan.fabrolia$anySectionInChunk(packedChunkPos, HAS_LIVE_PEARL)) {
                return "";
            }
            StringBuilder sb = new StringBuilder();
            int[] found = {0};
            scan.fabrolia$anySectionInChunk(packedChunkPos, section -> {
                for (Object ea : ((PearlSectionScan.Section) section).fabrolia$entities()) {
                    if (!(ea instanceof ThrownEnderpearl pearl) || pearl.isRemoved()) {
                        continue;
                    }
                    found[0]++;
                    if (found[0] > MAX_LISTED) {
                        continue;
                    }
                    String owner;
                    try {
                        var o = pearl.getOwner();
                        owner = o != null ? String.valueOf(o.getUUID()) : "?";
                    } catch (Throwable t) {
                        owner = "?";
                    }
                    sb.append(found[0] == 1 ? " " : ", ")
                            .append(pearl.getUUID())
                            .append('@').append(pearl.blockPosition().toShortString())
                            .append("(owner ").append(owner).append(')');
                }
                return false;
            });
            if (found[0] > MAX_LISTED) {
                sb.append(" (+").append(found[0] - MAX_LISTED).append(" more)");
            }
            return sb.toString();
        } catch (Throwable t) {
            return " <scan failed: " + t + ">";
        }
    }

    /** Records an engaged ticket hold; aggregated into a periodic summary line. */
    public static void holdEngaged(ServerLevel level, long packedChunkPos, String probe) {
        HOLDS_ENGAGED.increment();
        latestHold = ChunkPos.unpack(packedChunkPos) + " " + probe;
        maybeSummarizeSelfHeal();
    }

    /** Records a held ticket that renewed out of hold; aggregated into the periodic summary. */
    public static void holdHealed(ServerLevel level, long packedChunkPos, int heldPasses) {
        HOLDS_HEALED.increment();
        MAX_HEAL_PASSES.accumulateAndGet(heldPasses, Math::max);
        maybeSummarizeSelfHeal();
    }

    private static final long SELF_HEAL_SUMMARY_INTERVAL_NANOS = 300_000_000_000L;
    private static final LongAdder HOLDS_ENGAGED = new LongAdder();
    private static final LongAdder HOLDS_HEALED = new LongAdder();
    private static final AtomicInteger MAX_HEAL_PASSES = new AtomicInteger();
    private static final AtomicLong SELF_HEAL_WINDOW_START = new AtomicLong(System.nanoTime());
    private static volatile String latestHold = "";

    private static void maybeSummarizeSelfHeal() {
        long now = System.nanoTime();
        long start = SELF_HEAL_WINDOW_START.get();
        if (now - start < SELF_HEAL_SUMMARY_INTERVAL_NANOS
                || !SELF_HEAL_WINDOW_START.compareAndSet(start, now)) {
            return;
        }
        long engaged = HOLDS_ENGAGED.sumThenReset();
        long healed = HOLDS_HEALED.sumThenReset();
        int maxPasses = MAX_HEAL_PASSES.getAndSet(0);
        LOG.info("[pearl-ticket] self-heal summary (last {}s): {} hold(s) engaged, {} healed "
                        + "(max {} passes); latest hold {}",
                (now - start) / 1_000_000_000L, engaged, healed, maxPasses, latestHold);
    }

    /** Logs when a hold hits its leak bound and releases the ticket to vanilla expiry. */
    public static void holdReleased(ServerLevel level, long packedChunkPos, int heldPasses) {
        emit(() -> "hold budget exhausted at " + ChunkPos.unpack(packedChunkPos) + " after " + heldPasses
                + " passes — releasing ticket to vanilla expiry; pearl(s):" + livePearlsInChunk(level, packedChunkPos));
    }

    /** Logs if an ENDER_PEARL ticket expires while a live pearl is still in the chunk. */
    public static void expired(ServerLevel level, long packedChunkPos) {
        String pearls = livePearlsInChunk(level, packedChunkPos);
        if (!pearls.isEmpty()) {
            emit(() -> "ender_pearl ticket EXPIRED at " + ChunkPos.unpack(packedChunkPos)
                    + " with live pearl(s):" + pearls);
        }
    }

    /** Logs if a chunk holding a live pearl leaves entity-ticking after a completed wave. */
    public static void frozen(ServerLevel level, long packedChunkPos) {
        if (!level.getServer().isRunning()) {
            return; // shutdown unload cascade
        }
        String pearls = livePearlsInChunk(level, packedChunkPos);
        if (!pearls.isEmpty()) {
            emit(() -> "chunk " + ChunkPos.unpack(packedChunkPos) + " LEFT entity-ticking with live ender pearl(s):"
                    + pearls);
        }
    }
}
