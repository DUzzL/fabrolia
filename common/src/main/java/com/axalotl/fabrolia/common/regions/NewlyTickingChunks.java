package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;

import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * FIX11 26.4, owner question 11: the first tick of a block entity in a chunk that has just started ticking.
 *
 * <p>Vanilla ticks a block entity in its level's block-entity phase when three inputs hold:
 * {@code shouldTickBlocksAt} (the completed simulation level), the chunk's full status (at least
 * {@code BLOCK_TICKING}) and "entities loaded" for the chunk ({@code LevelChunk.isTicking}). Main changes them at
 * fixed points of its tick:
 * <ul>
 *   <li>the simulation level in {@code DistanceManager.runAllUpdates} (the chunk source tick, or between ticks);</li>
 *   <li>"entities loaded" in {@code PersistentEntitySectionManager.processPendingLoads}, which the level runs in
 *       its entity management, after the block-entity phase.</li>
 * </ul>
 * So vanilla's block-entity phase of tick T sees a change made before that phase of tick T, and a change made
 * after it from tick T+1 on. (The full status follows the loading level, which never lies above the simulation
 * level, so it is never the input that holds last.)
 *
 * <p>An island runs its block-entity pass of tick L on a worker, at a wall time that can lie after Main's
 * entity management of L (or later): it then read "entities loaded" one tick before vanilla's phase did, and a
 * block entity of a chunk just loaded from disk ticked first one tick early (NeoForge probe 1.3.0, run c:
 * NeoForge loads the entities at the tail of tick 711 and ticks at 712; d6 loaded them at the tail of 706 and
 * the island's unit of 706, run after that tail, ticked at 706).
 *
 * <p>Main therefore stamps each change of an input to "ticking" with the first tick whose block-entity phase of
 * that level sees it ({@link #visibleFrom}), before the change becomes visible to the workers, and an island's
 * block-entity tick of tick L in a stamped chunk waits until L reaches the stamp ({@link #ticksAt}). Only the
 * start of ticking is delayed; a chunk that stops ticking stops at once, as before. Main reads the inputs at
 * vanilla's point itself and is never held back. A stamp is dropped once every island of the level is past it
 * ({@link #atMainSlot}); past {@link #CAP} live stamps the oldest are dropped early (counted
 * {@code newlyTickingDropped}: such a chunk's block entities may then tick one tick early, the old behaviour).
 *
 * <p>Not covered (named in report 4.2): a change Main makes between the publish of tick T and the level's
 * block-entity phase of T (the chunk source tick of T) can come after an island already ran its pass of T;
 * the island then ticks such a chunk first at T+1.
 *
 * <p>Scheduled ticks (FIX11 26.4 step 6). Vanilla collects a chunk's due scheduled ticks in the level's
 * scheduled-tick phase, at the head of the level tick, when {@code isPositionTickingWithEntitiesLoaded} holds (the
 * same inputs). A second stamp per chunk ({@link #schedTicksAt}) holds the first tick whose scheduled-tick phase
 * sees the change, measured against Main's scheduled-tick slot ({@link #atSchedSlot}); the slot comes before the
 * chunk source tick, so a change made there is seen by the scheduled ticks one tick later than by the block
 * entities. An island lane treats a stamped chunk below its stamp as vanilla's per-container refusal (the
 * container stays indexed and is offered again at the next tick), never as a hold of the unit: a hold would keep
 * the island at the same tick, which can never reach the stamp. Block events follow (they come from scheduled
 * ticks and block entities). Random ticks are not stamped: the step 6 probe found them within vanilla's spread.
 */
public final class NewlyTickingChunks {

    /** Live stamps above which the oldest are dropped ({@code newlyTickingDropped}). */
    static final int CAP = 65_536;
    /** How far below Main's tick a dropped stamp may lie when the cap is hit. */
    static final long CAP_KEEP_TICKS = 1_200L;

    static final LongAdder STAMPED = new LongAdder();
    static final LongAdder HELD = new LongAdder();
    static final LongAdder PRUNED = new LongAdder();
    static final LongAdder DROPPED = new LongAdder();
    static final LongAdder SCHED_HELD = new LongAdder();
    static final LongAdder SCHED_PRUNED = new LongAdder();
    static final LongAdder SCHED_DROPPED = new LongAdder();

    /** The level's chunk map owns one instance ({@code ChunkMapMixin}). */
    public interface Access {
        NewlyTickingChunks fabrolia$newlyTickingChunks();
    }

    /** Installed on the level's entity manager, which has no level reference of its own. */
    public interface EntitySink {
        void fabrolia$setNewlyTickingChunks(NewlyTickingChunks chunks);
    }

    private final ServerLevel level;
    /** Chunk key to the first tick whose block-entity phase of this level sees the chunk ticking. */
    private final ConcurrentHashMap<Long, Long> since = new ConcurrentHashMap<>();
    /** Game time of Main's last block-entity slot of this level; Main writes it. */
    private volatile long lastMainSlot = Long.MIN_VALUE;
    /** Chunk key to the first tick whose scheduled-tick phase of this level sees the chunk ticking. */
    private final ConcurrentHashMap<Long, Long> schedSince = new ConcurrentHashMap<>();
    /** Game time of Main's last scheduled-tick slot of this level; Main writes it. */
    private volatile long lastSchedSlot = Long.MIN_VALUE;

    public NewlyTickingChunks(ServerLevel level) {
        this.level = level;
    }

    public static NewlyTickingChunks of(ServerLevel level) {
        return ((Access) level.getChunkSource().chunkMap).fabrolia$newlyTickingChunks();
    }

    /** The level's stamps for the island scheduled-tick lanes; null for a level without Fabrolia's chunk map (unit
     *  tests): its lanes then read vanilla's inputs only. */
    static NewlyTickingChunks ofOrNull(ServerLevel level) {
        if (level == null) return null;
        var source = level.getChunkSource();
        if (source == null || !(((Object) source.chunkMap) instanceof Access access)) return null;
        return access.fabrolia$newlyTickingChunks();
    }

    /** The first tick whose block-entity slot of this level comes after a change Main makes at game time {@code now}. */
    long visibleFrom(long now) {
        return lastMainSlot >= now ? now + 1 : now;
    }

    /** The first tick whose scheduled-tick slot of this level comes after a change Main makes at game time {@code now}. */
    long visibleFromSched(long now) {
        return lastSchedSlot >= now ? now + 1 : now;
    }

    /** Main, before the change is visible: the chunk's block entities may tick from {@link #visibleFrom} on.
     *  The time is Main's game time (the raw counter), also if a caller runs elsewhere. */
    public void entered(long chunkKey) {
        entered(chunkKey, IslandClock.wallTime(level));
    }

    void entered(long chunkKey, long mainGameTime) {
        since.put(chunkKey, visibleFrom(mainGameTime));
        schedSince.put(chunkKey, visibleFromSched(mainGameTime));
        STAMPED.increment();
    }

    /**
     * Whether a block entity of the chunk may tick in this thread's tick. True on Main and off islands (they read
     * the inputs at vanilla's point); on an island, true once its tick reached the chunk's stamp.
     */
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

    /**
     * Island scheduled-tick lanes: whether the due containers of the chunk may be collected at the island's tick
     * {@code tick}. False is vanilla's per-container refusal of that tick (the caller keeps the container indexed
     * and never holds the unit for it).
     */
    public boolean schedTicksAt(long chunkKey, long tick) {
        if (schedSince.isEmpty()) return true;
        Long from = schedSince.get(chunkKey);
        if (from == null || from <= tick) return true;
        SCHED_HELD.increment();
        return false;
    }

    /** Main, at the head of each of the level's scheduled-tick slots (block and fluid; the second is a no-op). */
    public static void atSchedSlot(ServerLevel level) {
        of(level).schedSlot(IslandClock.wallTime(level));
    }

    void schedSlot(long now) {
        lastSchedSlot = now;
    }

    /** Main, at the head of the level's block-entity slot. */
    public static void atMainSlot(ServerLevel level) {
        NewlyTickingChunks chunks = of(level);
        long now = IslandClock.wallTime(level);
        chunks.mainSlot(now, chunks.since.isEmpty() && chunks.schedSince.isEmpty()
                ? Long.MAX_VALUE : nextIslandTick(level));
    }

    /** Main's block-entity slot of tick {@code now}; {@code nextIslandTick} is the lowest tick an island can still run. */
    void mainSlot(long now, long nextIslandTick) {
        lastMainSlot = now;
        if (since.isEmpty() && schedSince.isEmpty()) return;
        prune(Math.min(now, nextIslandTick), now);
    }

    /** The lowest tick any island of the level can still run (its next unit); MAX_VALUE without islands. */
    private static long nextIslandTick(ServerLevel level) {
        RegionizedServer rs = RegionScheduler.forLevel(level);
        if (rs == null) return Long.MAX_VALUE;
        long min = Long.MAX_VALUE;
        for (IslandRegistry.PIsland island : rs.islandRegistry().islands()) {
            min = Math.min(min, island.logicalTick + 1L);
        }
        return min;
    }

    /** Drops stamps no island can still be before ({@code from <= reached}); past {@link #CAP}, also old ones. */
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
