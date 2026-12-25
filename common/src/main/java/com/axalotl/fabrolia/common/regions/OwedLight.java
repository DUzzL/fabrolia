package com.axalotl.fabrolia.common.regions;

import it.unimi.dsi.fastutil.longs.Long2BooleanArrayMap;
import it.unimi.dsi.fastutil.longs.Long2BooleanMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.chunk.status.ChunkStatus;

import java.util.concurrent.atomic.LongAdder;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * The block changes of an island's tick that the light engine has not heard of yet.
 *
 * <p>Vanilla works out light between two ticks: only the server thread starts the engine, while it waits for its next
 * tick. Whatever looks at the light in tick T (a mob that may burn, a spawn, a daylight detector) sees it as it was
 * before T, and in T+1 it is up to date. An island has its tick while the server thread already waits. The engine
 * could answer in the middle of that tick, and it did so for all changes the server thread had made ahead of it. What
 * the island changed after the server thread's last look for work got its light only when something woke that thread.
 *
 * <p>So the changes wait here until the island's tick is over: its own ones, and those the server thread made in its
 * chunks ahead of that tick. Then the engine gets them and starts at once.
 *
 * <p>A change that the engine hears of too early shows one tick early. One that it never hears of leaves wrong light
 * behind, and so do two changes of one chunk in the wrong order: the engine keeps no light for a section that it
 * believes to be empty. Where no tick of an island is to come (a frozen server, a mod's thread, a chunk without an
 * island) the engine therefore hears of a change at once, after all that still waits for that chunk, and
 * {@link #sweep} leaves nothing behind at an island that stands still.
 */
public final class OwedLight {

    /** Vanilla's threaded light engine, and a mod's engine that extends it. */
    public interface Starter {
        /** Any thread: the changes of one chunk. */
        void fabrolia$hear(long chunkKey, Changes changes);

        /** Any thread: the engine looks for work once it has taken in everything it was told so far. */
        void fabrolia$startBehindQueue(long chunkKey);

        /**
         * Whether the engine takes changes in on every thread, and of every chunk. Vanilla's does. ScalableLux does it on
         * the server thread only, unless C2ME is there: from any other thread it passes them on to that one. And it
         * forgets a change if the chunk is out of sight by then.
         */
        boolean fabrolia$hearsEverywhere();
    }

    /**
     * What the engine is told of one chunk: which blocks to look at again, and which sections are empty or no longer
     * empty. {@code since} is Main's published tick at the first of these changes.
     */
    public record Changes(LongOpenHashSet blocks, Long2BooleanArrayMap sections, long since) {
        private Changes(long since) {
            this(new LongOpenHashSet(), new Long2BooleanArrayMap(), since);
        }

        /** {@code later} came after these. */
        private void add(Changes later) {
            blocks.addAll(later.blocks);
            sections.putAll(later.sections);
        }

        public void tell(BiConsumer<SectionPos, Boolean> sectionIsEmpty, Consumer<BlockPos> checkBlock) {
            for (Long2BooleanMap.Entry section : sections.long2BooleanEntrySet()) {
                sectionIsEmpty.accept(SectionPos.of(section.getLongKey()), section.getBooleanValue());
            }
            for (LongIterator it = blocks.iterator(); it.hasNext(); ) checkBlock.accept(BlockPos.of(it.nextLong()));
        }
    }

    private static final long NOTHING = Long.MAX_VALUE;
    /** So many of Main's ticks a change waits at most for an island that does not get on. */
    static final long LONGEST_WAIT = 20L;

    static final LongAdder BLOCKS = new LongAdder();
    static final LongAdder HANDED_OVER = new LongAdder();
    static final LongAdder SWEPT = new LongAdder();

    // Under this object's monitor, and the engine is told under it too: so it hears of the changes in their order.
    private Long2ObjectLinkedOpenHashMap<Changes> chunks = new Long2ObjectLinkedOpenHashMap<>();
    /** The last hand-over. The engine may still be at work there. */
    private Long2ObjectLinkedOpenHashMap<Changes> told = new Long2ObjectLinkedOpenHashMap<>();
    /** Main's published tick at the oldest change. */
    private volatile long since = NOTHING;
    /** {@link IslandRegistry#lightForMain}: the server thread has been asked to look here. */
    private boolean posted;

    /** Any thread, in place of {@code checkBlock}: false if the engine has to hear of the change now. */
    public static boolean checkLater(Level level, BlockPos pos) {
        IslandRegistry.PIsland island = islandToTick(level, pos);
        if (island == null) return false;
        island.light.addBlock(pos.asLong(), MainClock.tick());
        return true;
    }

    /** Any thread, in place of {@code updateSectionStatus}: false if the engine has to hear of the change now. */
    public static boolean sectionLater(Level level, BlockPos pos, boolean empty) {
        IslandRegistry.PIsland island = islandToTick(level, pos);
        if (island == null) return false;
        island.light.addSection(SectionPos.asLong(pos), empty, MainClock.tick());
        return true;
    }

    /** The island in whose tick the change belongs, or null if the engine hears of it now. */
    private static IslandRegistry.PIsland islandToTick(Level level, BlockPos pos) {
        if (!(level instanceof ServerLevel server)) return null;
        long chunkKey = ChunkPos.pack(pos);
        IslandRegistry.PIsland island;
        if (Thread.currentThread() instanceof RegionWorkerThread) {
            island = IslandMainCall.runningIsland();
            if (island != null && (island.level != server || !hasToTick(island, MainClock.tick()))) island = null;
        } else {
            RegionizedServer rs = RegionScheduler.publishedForLevel(server);
            island = rs != null && server.getServer().isSameThread() && server.tickRateManager().runsNormally()
                    ? ownerToTick(rs, chunkKey) : null;
        }
        if (island == null) tellOfChunk(server, chunkKey);
        return island;
    }

    /** Physical Main: the island of the chunk if it still has to run, or to end, the tick that Main is in. */
    private static IslandRegistry.PIsland ownerToTick(RegionizedServer rs, long chunkKey) {
        IslandRegistry.PIsland island = rs.asyncActive ? rs.islandOwnerOfChunk(chunkKey) : null;
        return island != null && hasToTick(island, MainClock.currentTick()) ? island : null;
    }

    static boolean hasToTick(IslandRegistry.PIsland island, long tick) {
        return island.logicalTick < tick || island.domain.unitGameTime > island.logicalTick;
    }

    synchronized void addBlock(long pos, long tick) {
        ofChunk(chunkOfBlock(pos), tick).blocks.add(pos);
    }

    synchronized void addSection(long section, boolean empty, long tick) {
        ofChunk(chunkOfSection(section), tick).sections.put(section, empty);
    }

    private Changes ofChunk(long chunkKey, long tick) {
        Changes changes = chunks.get(chunkKey);
        if (changes == null) {
            chunks.put(chunkKey, changes = new Changes(tick));
            since = Math.min(since, tick);
        }
        return changes;
    }

    private static long chunkOfBlock(long pos) {
        return ChunkPos.pack(BlockPos.getX(pos) >> 4, BlockPos.getZ(pos) >> 4);
    }

    private static long chunkOfSection(long section) {
        return ChunkPos.pack(SectionPos.x(section), SectionPos.z(section));
    }

    /** The end of the island's tick, still under its claim; and Main, for changes that no tick hands over. */
    void handOver(RegionizedServer rs) {
        if (since == NOTHING) return;
        Starter engine = (Starter) rs.level.getChunkSource().getLightEngine();
        synchronized (this) {
            if (chunks.isEmpty()) return;
            for (Long2ObjectMap.Entry<Changes> chunk : chunks.long2ObjectEntrySet()) {
                tell(rs, engine, chunk.getLongKey(), chunk.getValue());
            }
            engine.fabrolia$startBehindQueue(chunks.firstLongKey());
            HANDED_OVER.increment();
            Long2ObjectLinkedOpenHashMap<Changes> before = told;
            before.clear();
            told = chunks;
            chunks = before;
            since = NOTHING;
        }
        rs.islandRegistry.lightForMain.pass(rs);
    }

    /** Under the monitor of the island's light. */
    private static void tell(RegionizedServer rs, Starter engine, long chunkKey, Changes changes) {
        BLOCKS.add(changes.blocks.size());
        if (engine.fabrolia$hearsEverywhere()) {
            engine.fabrolia$hear(chunkKey, changes);
        } else {
            rs.islandRegistry.lightForMain.add(chunkKey, changes);
        }
    }

    /**
     * Any thread, for {@link IslandRegistry#lightForMain}: Main tells the engine, outside of all monitors, because the
     * engine takes tickets for the chunks. What stays belongs to chunks that are out of sight, for they unload. Each
     * comes back for it ({@link #tellOfUnloading}), unless a level save takes it as it is.
     */
    private void pass(RegionizedServer rs) {
        if (since == NOTHING) return;
        ServerChunkCache chunkSource = rs.level.getChunkSource();
        if (!rs.level.getServer().isSameThread()) {
            synchronized (this) {
                if (posted || chunks.isEmpty()) return;
                posted = true;
            }
            chunkSource.mainThreadProcessor.execute(() -> pass(rs));
            return;
        }
        RegionTickingAccess unloads = (RegionTickingAccess) chunkSource.chunkMap;
        Long2ObjectLinkedOpenHashMap<Changes> now = new Long2ObjectLinkedOpenHashMap<>();
        synchronized (this) {
            posted = false;
            for (var left = chunks.long2ObjectEntrySet().iterator(); left.hasNext(); ) {
                Long2ObjectMap.Entry<Changes> chunk = left.next();
                if (chunkSource.getVisibleChunkIfPresent(chunk.getLongKey()) == null
                        && unloads.fabrolia$unloading(chunk.getLongKey()) != null) continue;
                now.put(chunk.getLongKey(), chunk.getValue());
                left.remove();
            }
            if (chunks.isEmpty()) since = NOTHING;
        }
        if (now.isEmpty()) return;
        Starter engine = (Starter) chunkSource.getLightEngine();
        for (Long2ObjectMap.Entry<Changes> chunk : now.long2ObjectEntrySet()) {
            engine.fabrolia$hear(chunk.getLongKey(), chunk.getValue());
        }
        engine.fabrolia$startBehindQueue(now.firstLongKey());
    }

    /**
     * Any thread: the engine hears of all that still waits for this chunk, before it hears of a newer change, forgets
     * the chunk, or somebody saves or sends the chunk's light.
     *
     * @return whether the engine may still be at work on the last changes of the chunk
     */
    public static boolean tellOfChunk(LevelHeightAccessor level, long chunkKey) {
        RegionizedServer rs = level instanceof ServerLevel server ? RegionScheduler.publishedForLevel(server) : null;
        if (rs == null) return false;
        IslandRegistry.PIsland island = rs.islandOwnerOfChunk(chunkKey);
        boolean owed = island != null && island.light.tellOf(chunkKey, rs);
        rs.islandRegistry.lightForMain.pass(rs);
        return owed;
    }

    private synchronized boolean tellOf(long chunkKey, RegionizedServer rs) {
        Changes changes = chunks.remove(chunkKey);
        if (changes == null) return told.remove(chunkKey) != null;
        if (chunks.isEmpty()) since = NOTHING;
        Starter engine = (Starter) rs.level.getChunkSource().getLightEngine();
        tell(rs, engine, chunkKey, changes);
        engine.fabrolia$startBehindQueue(chunkKey);
        return true;
    }

    /**
     * Physical Main, for a chunk that unloads: the engine hears of its last changes, as in {@link #tellOfChunk}.
     * ScalableLux lights chunks in sight only. In vanilla a change makes it hold the chunk until its light is done; here
     * a change this late brings the chunk back.
     */
    public static boolean tellOfUnloading(ServerLevel level, long chunkKey) {
        boolean told = tellOfChunk(level, chunkKey);
        RegionizedServer rs = RegionScheduler.publishedForLevel(level);
        return rs != null && rs.islandRegistry.lightForMain.bringBack(rs, chunkKey) || told;
    }

    /** For {@link IslandRegistry#lightForMain}. */
    private boolean bringBack(RegionizedServer rs, long chunkKey) {
        if (since == NOTHING) return false;
        synchronized (this) {
            if (!chunks.containsKey(chunkKey)) return false;
        }
        rs.level.getChunkSource().getChunk(ChunkPos.getX(chunkKey), ChunkPos.getZ(chunkKey), ChunkStatus.FULL, true);
        pass(rs);
        return true;
    }

    /** Physical Main, in a rebuild under all claims: all of it goes to {@code other}, behind what waits there. */
    synchronized void leaveTo(OwedLight other) {
        for (Long2ObjectMap.Entry<Changes> chunk : chunks.long2ObjectEntrySet()) {
            other.add(chunk.getLongKey(), chunk.getValue());
        }
        chunks.clear();
        since = NOTHING;
    }

    private synchronized void add(long chunkKey, Changes later) {
        Changes changes = chunks.putIfAbsent(chunkKey, later);
        if (changes != null) changes.add(later);
        since = Math.min(since, later.since);
    }

    /** Physical Main, in a rebuild under all claims, once the new islands own their chunks. */
    static void carryAtRebuild(RegionizedServer rs) {
        OwedLight all = rs.islandRegistry.lightOfEndedIslands;
        for (IslandRegistry.PIsland island : rs.islandRegistry.identitySnapshot()) island.light.leaveTo(all);
        OwedLight now = new OwedLight();
        for (Long2ObjectMap.Entry<Changes> chunk : all.chunks.long2ObjectEntrySet()) {
            IslandRegistry.PIsland island = ownerToTick(rs, chunk.getLongKey());
            (island == null ? now : island.light).add(chunk.getLongKey(), chunk.getValue());
        }
        all.chunks.clear();
        all.since = NOTHING;
        now.handOver(rs);
    }

    /**
     * Physical Main, after each of its ticks: an island that has no tick to come any more hands over what is left.
     *
     * @param idle Main's tick ticked no level (an empty server pauses)
     */
    static void sweep(boolean idle) {
        for (RegionizedServer rs : RegionScheduler.publishedLevels()) {
            rs.islandRegistry.lightForMain.pass(rs);   // a chunk that was out of sight can be back
            boolean still = idle || !rs.asyncActive || !rs.level.tickRateManager().runsNormally();
            for (IslandRegistry.PIsland island : rs.islandRegistry.identitySnapshot()) {
                long since = island.light.since;
                if (since == NOTHING) continue;
                if (still ? island.unitInFlight() : MainClock.tick() - since <= LONGEST_WAIT) continue;
                SWEPT.increment();
                island.light.handOver(rs);
            }
        }
    }

    /** Physical Main, at the end of the scheduler's stop: vanilla goes on without the islands. */
    static void handOverAll(RegionizedServer rs) {
        rs.islandRegistry.lightOfEndedIslands.handOver(rs);
        for (IslandRegistry.PIsland island : rs.islandRegistry.identitySnapshot()) island.light.handOver(rs);
        OwedLight forMain = rs.islandRegistry.lightForMain;
        long[] left;
        synchronized (forMain) {
            left = forMain.chunks.keySet().toLongArray();
        }
        for (long chunkKey : left) forMain.bringBack(rs, chunkKey);
    }

    static String diagnostics() {
        return " lightBlocks=" + BLOCKS.sum() + " lightHandedOver=" + HANDED_OVER.sum() + " lightSwept=" + SWEPT.sum();
    }
}
