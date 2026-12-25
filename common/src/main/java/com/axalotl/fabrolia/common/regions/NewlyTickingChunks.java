package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;

import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * Stamps chunks entering ticking state with the first tick whose block-entity ({@link #ticksAt})
 * and scheduled-tick ({@link #schedTicksAt}) phases may see them, preventing island workers from
 * ticking a newly loaded chunk one tick ahead of Main's corresponding phase.
 *
 * <p>Only start of ticking is delayed; stopping takes effect immediately. Stamps are pruned once
 * every island is past them ({@link #atMainSlot}), or oldest entries dropped past {@link #CAP}.
 * Limit: a change Main makes between publishing T and the level's block-entity phase can reach an island that
 * already ran T; the first tick is then T+1.
 */
public final class NewlyTickingChunks {

    static final int CAP = 65_536;
    static final long CAP_KEEP_TICKS = 1_200L;

    static final LongAdder STAMPED = new LongAdder();
    static final LongAdder HELD = new LongAdder();
    static final LongAdder PRUNED = new LongAdder();
    static final LongAdder DROPPED = new LongAdder();
    static final LongAdder SCHED_HELD = new LongAdder();
    static final LongAdder SCHED_PRUNED = new LongAdder();
    static final LongAdder SCHED_DROPPED = new LongAdder();

    /** Owned by the level's chunk map ({@code ChunkMapMixin}). */
    public interface Access {
        NewlyTickingChunks fabrolia$newlyTickingChunks();
    }

    /** Installed on the level's entity manager (which has no level reference). */
    public interface EntitySink {
        void fabrolia$setNewlyTickingChunks(NewlyTickingChunks chunks);
    }

    private final ServerLevel level;
    private final ConcurrentHashMap<Long, Long> since = new ConcurrentHashMap<>();
    private volatile long lastMainSlot = Long.MIN_VALUE;
    private final ConcurrentHashMap<Long, Long> schedSince = new ConcurrentHashMap<>();
    private volatile long lastSchedSlot = Long.MIN_VALUE;

    public NewlyTickingChunks(ServerLevel level) {
        this.level = level;
    }

    public static NewlyTickingChunks of(ServerLevel level) {
        return ((Access) level.getChunkSource().chunkMap).fabrolia$newlyTickingChunks();
    }

    static NewlyTickingChunks ofOrNull(ServerLevel level) {
        if (level == null) return null;
        var source = level.getChunkSource();
        if (source == null || !(((Object) source.chunkMap) instanceof Access access)) return null;
        return access.fabrolia$newlyTickingChunks();
    }

    long visibleFrom(long now) {
        return lastMainSlot >= now ? now + 1 : now;
    }

    long visibleFromSched(long now) {
        return lastSchedSlot >= now ? now + 1 : now;
    }

    /** Called by Main before the ticking-input change becomes visible to workers. */
    public void entered(long chunkKey) {
        entered(chunkKey, IslandClock.wallTime(level));
    }

    void entered(long chunkKey, long mainGameTime) {
        since.put(chunkKey, visibleFrom(mainGameTime));
        schedSince.put(chunkKey, visibleFromSched(mainGameTime));
        STAMPED.increment();
    }

    /** True off islands, or on an island once its tick has reached the chunk's stamp. */
    public static boolean ticksAt(ServerLevel level, long chunkKey) {
        long tick = IslandClock.contextTime();
        if (tick < 0L) return true;
        return of(level).ticksAt(chunkKey, tick);
    }

    boolean ticksAt(long chunkKey, long tick) {
        if (since.isEmpty()) return true;
        Long from = since.get(chunkKey);
        if (from == null || from <= tick) return true;
        HELD.increment();
        return false;
    }

    /** Whether an island scheduled-tick lane may collect containers of {@code chunkKey} at {@code tick}. */
    public boolean schedTicksAt(long chunkKey, long tick) {
        if (schedSince.isEmpty()) return true;
        Long from = schedSince.get(chunkKey);
        if (from == null || from <= tick) return true;
        SCHED_HELD.increment();
        return false;
    }

    public static void atSchedSlot(ServerLevel level) {
        of(level).schedSlot(IslandClock.wallTime(level));
    }

    void schedSlot(long now) {
        lastSchedSlot = now;
    }

    public static void atMainSlot(ServerLevel level) {
        NewlyTickingChunks chunks = of(level);
        long now = IslandClock.wallTime(level);
        chunks.mainSlot(now, chunks.since.isEmpty() && chunks.schedSince.isEmpty()
                ? Long.MAX_VALUE : nextIslandTick(level));
    }

    void mainSlot(long now, long nextIslandTick) {
        lastMainSlot = now;
        if (since.isEmpty() && schedSince.isEmpty()) return;
        prune(Math.min(now, nextIslandTick), now);
    }

    private static long nextIslandTick(ServerLevel level) {
        RegionizedServer rs = RegionScheduler.forLevel(level);
        if (rs == null) return Long.MAX_VALUE;
        long min = Long.MAX_VALUE;
        for (IslandRegistry.PIsland island : rs.islandRegistry().islands()) {
            min = Math.min(min, island.logicalTick + 1L);
        }
        return min;
    }

    void prune(long reached, long now) {
        prune(since, reached, now, PRUNED, DROPPED);
        prune(schedSince, reached, now, SCHED_PRUNED, SCHED_DROPPED);
    }

    private static void prune(ConcurrentHashMap<Long, Long> stamps, long reached, long now,
                              LongAdder pruned, LongAdder dropped) {
        if (stamps.isEmpty()) return;
        for (Iterator<Map.Entry<Long, Long>> it = stamps.entrySet().iterator(); it.hasNext(); ) {
            if (it.next().getValue() <= reached) {
                it.remove();
                pruned.increment();
            }
        }
        if (stamps.size() <= CAP) return;
        long floor = now - CAP_KEEP_TICKS;
        for (Iterator<Map.Entry<Long, Long>> it = stamps.entrySet().iterator(); it.hasNext(); ) {
            if (it.next().getValue() <= floor) {
                it.remove();
                dropped.increment();
            }
        }
    }

    int size() {
        return since.size();
    }

    int schedSize() {
        return schedSince.size();
    }

    static long key(int chunkX, int chunkZ) {
        return ChunkPos.pack(chunkX, chunkZ);
    }

    static String diagnostics() {
        return " newlyTickingStamped=" + STAMPED.sum()
                + " newlyTickingHeld=" + HELD.sum()
                + " newlyTickingPruned=" + PRUNED.sum()
                + " newlyTickingDropped=" + DROPPED.sum()
                + " newlyTickingSchedHeld=" + SCHED_HELD.sum()
                + " newlyTickingSchedPruned=" + SCHED_PRUNED.sum()
                + " newlyTickingSchedDropped=" + SCHED_DROPPED.sum();
    }
}
