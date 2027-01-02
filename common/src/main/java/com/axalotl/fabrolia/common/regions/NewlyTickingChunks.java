package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * Stamps chunks entering ticking state with the first tick whose block-entity ({@link #ticksAt})
 * and scheduled-tick ({@link #schedTicksAt}) phases may see them, preventing island workers from
 * ticking a newly loaded chunk one tick ahead of Main's corresponding phase.
 *
 * <p>Only start of ticking is delayed; stopping takes effect immediately. A stamp goes when the chunk's island
 * reaches it, when every island is past it, or after {@link #KEEP_TICKS} ({@link #atMainSlot}).
 * Limit: a change Main makes between publishing T and the level's block-entity phase can reach an island that
 * already ran T; the first tick is then T+1.
 */
public final class NewlyTickingChunks {

    static final long KEEP_TICKS = 1_200L;

    static final LongAdder STAMPED = new LongAdder();
    static final LongAdder HELD = new LongAdder();
    static final LongAdder PRUNED = new LongAdder();
    static final LongAdder SCHED_HELD = new LongAdder();

    /** Owned by the level's chunk map ({@code ChunkMapMixin}). */
    public interface Access {
        NewlyTickingChunks fabrolia$newlyTickingChunks();
    }

    /** Installed on the level's entity manager (which has no level reference). */
    public interface EntitySink {
        void fabrolia$setNewlyTickingChunks(NewlyTickingChunks chunks);
    }

    private final ServerLevel level;
    private final ConcurrentHashMap<Long, Stamp> stamps = new ConcurrentHashMap<>();
    private volatile long lastMainSlot = Long.MIN_VALUE;
    private volatile long lastSchedSlot = Long.MIN_VALUE;

    /** First tick of each phase. */
    private record Stamp(long blockEntities, long scheduled) {
        long first() { return Math.min(blockEntities, scheduled); }
        long last() { return Math.max(blockEntities, scheduled); }
    }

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
        stamps.put(chunkKey, new Stamp(visibleFrom(mainGameTime), visibleFromSched(mainGameTime)));
        STAMPED.increment();
    }

    /** True off islands, or on an island once its tick has reached the chunk's stamp. */
    public static boolean ticksAt(ServerLevel level, long chunkKey) {
        long tick = IslandClock.contextTime();
        if (tick < 0L) return true;
        return of(level).ticksAt(chunkKey, tick);
    }

    boolean ticksAt(long chunkKey, long tick) {
        Stamp stamp = reached(chunkKey, tick);
        if (stamp == null || stamp.blockEntities <= tick) return true;
        HELD.increment();
        return false;
    }

    /** Whether an island scheduled-tick lane may collect containers of {@code chunkKey} at {@code tick}. */
    public boolean schedTicksAt(long chunkKey, long tick) {
        Stamp stamp = reached(chunkKey, tick);
        if (stamp == null || stamp.scheduled <= tick) return true;
        SCHED_HELD.increment();
        return false;
    }

    /** The chunk's stamp, or null once the island is past it: a later merge into a slower island must not hold it again. */
    private Stamp reached(long chunkKey, long tick) {
        if (stamps.isEmpty()) return null;
        Stamp stamp = stamps.get(chunkKey);
        if (stamp == null) return null;
        // An island far behind Main would leave the chunk standing until it has caught up: the chunk starts now.
        long ahead = stamp.first() - tick;
        Stamp start = ahead < MainClock.OVERLOAD_LAG ? stamp
                : new Stamp(stamp.blockEntities - ahead, stamp.scheduled - ahead);
        if (start.last() <= tick) {
            stamps.remove(chunkKey, stamp);
            return null;
        }
        if (start != stamp) stamps.replace(chunkKey, stamp, start);
        return start;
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
        chunks.mainSlot(now, chunks.stamps.isEmpty() ? Long.MAX_VALUE : nextIslandTick(level));
    }

    void mainSlot(long now, long nextIslandTick) {
        lastMainSlot = now;
        if (stamps.isEmpty()) return;
        long reached = Math.max(Math.min(now, nextIslandTick), now - KEEP_TICKS);
        stamps.values().removeIf(stamp -> {
            if (stamp.last() > reached) return false;
            PRUNED.increment();
            return true;
        });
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

    int size() {
        return stamps.size();
    }

    static long key(int chunkX, int chunkZ) {
        return ChunkPos.pack(chunkX, chunkZ);
    }

    static String diagnostics() {
        return " newlyTickingStamped=" + STAMPED.sum()
                + " newlyTickingHeld=" + HELD.sum()
                + " newlyTickingPruned=" + PRUNED.sum()
                + " newlyTickingSchedHeld=" + SCHED_HELD.sum();
    }
}
