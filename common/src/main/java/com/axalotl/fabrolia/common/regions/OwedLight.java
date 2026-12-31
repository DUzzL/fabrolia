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
 * Block/section lighting updates buffered during an island's tick so the light engine sees them
 * together at tick end instead of mid-tick. Updates without a pending island tick flush immediately;
 * {@link #sweep} flushes stalled islands.
 */
public final class OwedLight {

    /** Implemented by threaded light engines. */
    public interface Starter {
        void fabrolia$hear(long chunkKey, Changes changes);

        void fabrolia$startBehindQueue(long chunkKey);

        /** True when any thread may feed updates for any chunk (false for ScalableLux without C2ME). */
        boolean fabrolia$hearsEverywhere();
    }

    /** Pending block and section lighting changes for one chunk since Main tick {@code since}. */
    public record Changes(LongOpenHashSet blocks, Long2BooleanArrayMap sections, long since) {
        private Changes(long since) {
            this(new LongOpenHashSet(), new Long2BooleanArrayMap(), since);
        }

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
    static final long LONGEST_WAIT = 20L;

    static final LongAdder BLOCKS = new LongAdder();
    static final LongAdder HANDED_OVER = new LongAdder();
    static final LongAdder SWEPT = new LongAdder();

    // Guarded by this monitor; engine calls stay inside the monitor to preserve chunk order.
    private Long2ObjectLinkedOpenHashMap<Changes> chunks = new Long2ObjectLinkedOpenHashMap<>();
    private Long2ObjectLinkedOpenHashMap<Changes> told = new Long2ObjectLinkedOpenHashMap<>();
    private volatile long since = NOTHING;
    private boolean posted;

    /** Buffers {@code checkBlock}; returns false if the engine must be notified now. */
    public static boolean checkLater(Level level, BlockPos pos) {
        IslandRegistry.PIsland island = islandToTick(level, pos);
        if (island == null) return false;
        island.light.addBlock(pos.asLong(), MainClock.tick());
        return true;
    }

    /** Buffers {@code updateSectionStatus}; returns false if the engine must be notified now. */
    public static boolean sectionLater(Level level, BlockPos pos, boolean empty) {
        IslandRegistry.PIsland island = islandToTick(level, pos);
        if (island == null) return false;
        island.light.addSection(SectionPos.asLong(pos), empty, MainClock.tick());
        return true;
    }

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

    private static void tell(RegionizedServer rs, Starter engine, long chunkKey, Changes changes) {
        BLOCKS.add(changes.blocks.size());
        if (engine.fabrolia$hearsEverywhere()) {
            engine.fabrolia$hear(chunkKey, changes);
            submitted(rs, chunkKey);
        } else {
            rs.islandRegistry.lightForMain.add(chunkKey, changes);
        }
    }

    public static void submitted(Level level, BlockPos pos) {
        if (level instanceof ServerLevel server) {
            var rs = RegionScheduler.publishedForLevel(server);
            if (rs != null) submitted(rs, ChunkPos.pack(pos));
        }
    }

    private static void submitted(RegionizedServer rs, long chunk) {
        var waiting = rs.islandRegistry.teardownLights.get(chunk);
        if (waiting != null) waiting.lightSubmitted();
    }

    /** Drains {@link IslandRegistry#lightForMain} on Main outside monitors (engine takes chunk tickets). */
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
            submitted(rs, chunk.getLongKey());
        }
        engine.fabrolia$startBehindQueue(now.firstLongKey());
    }

    /** Flushes pending light changes for {@code chunkKey}; returns true if engine may still be lighting it. */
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

    /** Flushes pending light for an unloading chunk, reloading it if {@code lightForMain} still holds updates. */
    public static boolean tellOfUnloading(ServerLevel level, long chunkKey) {
        boolean told = tellOfChunk(level, chunkKey);
        RegionizedServer rs = RegionScheduler.publishedForLevel(level);
        return rs != null && rs.islandRegistry.lightForMain.bringBack(rs, chunkKey) || told;
    }

    private boolean bringBack(RegionizedServer rs, long chunkKey) {
        if (since == NOTHING) return false;
        synchronized (this) {
            if (!chunks.containsKey(chunkKey)) return false;
        }
        rs.level.getChunkSource().getChunk(ChunkPos.getX(chunkKey), ChunkPos.getZ(chunkKey), ChunkStatus.FULL, true);
        pass(rs);
        return true;
    }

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

    /** Main post-tick sweep: hands over buffered light from idle or stalled islands. */
    static void sweep(boolean idle) {
        for (RegionizedServer rs : RegionScheduler.publishedLevels()) {
            rs.islandRegistry.lightForMain.pass(rs);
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
