package com.axalotl.fabrolia.common.regions;

import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.jspecify.annotations.Nullable;

import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.LongFunction;

/**
 * One dense rectangle per island core. Holes, the frontier and unusually sparse islands use
 * the ordinary lookup. The rebuild replaces the geometry under the claims, not on every unit.
 *
 * <p>A claim pins neither tickets nor status futures. Each column lives only until the next
 * writer starts, including a write by Main while the coordinator is parked. A miss learns
 * only what the original operation actually returned; in particular a ticking chunk is not
 * proof of a checked FULL hit, a successful full future or a managed loading ticket.
 */
public final class IslandChunks {
    private static final int MAX_COLUMNS = 262_144;
    public static final int CHECKED = 1, TICKING = 2, ACCESSIBLE = 4, NOW = 8, PRESENT = 16, TICKING_FUTURE = 32;
    private static final int FULL = 64, BIOMES = 128, STARTS = 256, REFERENCES = 512;

    /** A checked hit also depends on target status, which can fall before the current status. */
    public interface ManagedHolder {}

    /** Even while stable. A vanilla map replacement can change identity without a status callback. */
    public interface Visibility {
        long fabrolia$visibleRevision();
    }

    private final ServerChunkCache source;
    private final Visibility visibility;
    private final int x0, z0, width, height;
    private final AtomicReferenceArray<Column> columns;

    private IslandChunks(ServerChunkCache source, Visibility visibility, int x0, int z0, int width, int height) {
        this.source = source;
        this.visibility = visibility;
        this.x0 = x0;
        this.z0 = z0;
        this.width = width;
        this.height = height;
        this.columns = new AtomicReferenceArray<>(width * height);
    }

    static @Nullable IslandChunks bind(ServerChunkCache source, LongSet cells, int shift) {
        if (source == null || source.getClass() != ServerChunkCache.class
                || !(source.chunkMap instanceof Visibility visibility)
                || source.chunkMap.getClass() != ChunkMap.class || !IslandChunkHooks.SAFE) return null;
        return build(source, visibility, cells, shift);
    }

    static @Nullable IslandChunks build(ServerChunkCache source, Visibility visibility, LongSet cells, int shift) {
        int minX = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
        for (var it = cells.iterator(); it.hasNext();) {
            long cell = it.nextLong();
            int x = ChunkPos.getX(cell), z = ChunkPos.getZ(cell);
            minX = Math.min(minX, x);
            maxX = Math.max(maxX, x);
            minZ = Math.min(minZ, z);
            maxZ = Math.max(maxZ, z);
        }
        long w = ((long) maxX - minX + 1) << shift, h = ((long) maxZ - minZ + 1) << shift;
        // At most four slots per owned chunk, and at most one MiB of compressed references.
        if (cells.isEmpty() || w > MAX_COLUMNS || h > MAX_COLUMNS
                || w * h > Math.min(MAX_COLUMNS, (long) cells.size() << (2 * shift + 2))) return null;
        var table = new IslandChunks(source, visibility, minX << shift, minZ << shift, (int) w, (int) h);
        int side = 1 << shift;
        for (var it = cells.iterator(); it.hasNext();) {
            long cell = it.nextLong();
            int x = ChunkPos.getX(cell) << shift, z = ChunkPos.getZ(cell) << shift;
            for (int dz = 0; dz < side; dz++) {
                int row = (z + dz - table.z0) * table.width + x - table.x0;
                for (int dx = 0; dx < side; dx++) table.columns.setPlain(row + dx, Column.EMPTY);
            }
        }
        return table;
    }

    public static @Nullable IslandChunks current(Object source) {
        if (!(Thread.currentThread() instanceof RegionWorkerThread worker)) return null;
        Region region = worker.currentRegion;
        EpochDomain domain = region != null ? region.domain : worker.currentDomain;
        IslandChunks table = domain == null ? null : domain.chunks;
        return table != null && table.source == source ? table : null;
    }

    public static @Nullable Column at(Object source, int x, int z) {
        IslandChunks table = current(source);
        return table == null ? null : table.column(x, z);
    }

    public @Nullable Column column(long key) {
        return column(ChunkPos.getX(key), ChunkPos.getZ(key));
    }

    /** Drop the strong reference as well as revoking reads when a cell remains partially populated. */
    void forget(long key) {
        int dx = ChunkPos.getX(key) - x0, dz = ChunkPos.getZ(key) - z0;
        if (Integer.compareUnsigned(dx, width) >= 0 || Integer.compareUnsigned(dz, height) >= 0) return;
        int index = dz * width + dx;
        if (columns.get(index) != null) columns.set(index, Column.EMPTY);
    }

    private @Nullable Column column(int x, int z) {
        int dx = x - x0, dz = z - z0;
        if (Integer.compareUnsigned(dx, width) >= 0 || Integer.compareUnsigned(dz, height) >= 0) return null;
        int index = dz * width + dx;
        Column value = columns.get(index);
        if (value == null || (value != Column.EMPTY && value.valid())) return value;
        return refresh(index, ChunkPos.pack(x, z));
    }

    private @Nullable Column refresh(int index, long key) {
        int stripe = WorkerChunkCache.stripe(key);
        long stamp = WorkerChunkCache.stableStamp(stripe);
        long revision = visibility.fabrolia$visibleRevision();
        if (stamp < 0 || (revision & 1) != 0) return null;
        // Two readers may install equivalent columns. Losing a positive answer costs one miss.
        Column result = new Column(visibility, revision, stripe, stamp);
        columns.set(index, result);
        return result;
    }

    static @Nullable ChunkAccess checked(ServerChunkCache source, long key) {
        var table = current(source);
        var column = table == null ? null : table.column(key);
        LevelChunk hit = column == null ? null : column.chunk(CHECKED);
        if (hit != null) return hit;
        ChunkHolder holder = source.getVisibleChunkIfPresent(key);
        ChunkAccess actual = holder == null ? null : holder.getChunkIfPresent(ChunkStatus.FULL);
        if (column != null && actual instanceof LevelChunk full && pinned(source, holder, key)) {
            column.record(CHECKED, full);
        }
        return actual;
    }

    /**
     * A managed FULL ticket pins the target at least at SERVER_ACCESSIBLE until setLevel.
     * A dependency alone does not: dropping it can revoke checked FULL before setStatus.
     * Do not cache those hits, even if the holder keeps the very same chunk.
     */
    public static boolean pinned(ServerChunkCache source, ChunkHolder holder, long key) {
        return holder.getClass() == ChunkHolder.class || (holder instanceof ManagedHolder
                && source.hasChunk(ChunkPos.getX(key), ChunkPos.getZ(key)));
    }

    /** Keep the original holder resolver (including prepared regional reads) on a miss. */
    public static @Nullable LevelChunk ticking(ServerChunkCache source, long key,
            @Nullable RegionalHolderLookup holders, int index, @Nullable LongFunction<ChunkHolder> visible) {
        var table = current(source);
        var column = table == null ? null : table.column(key);
        LevelChunk hit = column == null ? null : column.chunk(TICKING);
        if (hit != null) return hit;
        ChunkHolder holder = holders == null ? source.getVisibleChunkIfPresent(key) : holders.resolve(index, key, visible);
        LevelChunk actual = holder == null ? null : holder.getTickingChunk();
        if (column != null && actual != null) column.record(TICKING | NOW, actual);
        return actual;
    }

    public static int request(ChunkStatus status) {
        if (status == ChunkStatus.FULL) return FULL;
        if (status == ChunkStatus.BIOMES) return BIOMES;
        if (status == ChunkStatus.STRUCTURE_STARTS) return STARTS;
        if (status == ChunkStatus.STRUCTURE_REFERENCES) return REFERENCES;
        return 0;
    }

    public static final class Column {
        private static final Column EMPTY = new Column(null, 0, 0, 0);
        private final Visibility visibility;
        private final long revision, stamp;
        private final int stripe;
        private volatile int known;
        private volatile LevelChunk chunk;
        private volatile Object entityVisibility;
        private volatile Object entityLoad;

        public @Nullable Object entityState(boolean load) {
            return load ? entityLoad : entityVisibility;
        }

        public void recordEntityState(boolean load, Object state) {
            if (!valid()) return;
            if (load) entityLoad = state;
            else entityVisibility = state;
        }

        public boolean has(int fact) {
            return (known & fact) != 0;
        }

        public synchronized void confirm(int fact) {
            if (valid()) known |= fact;
        }

        private Column(Visibility visibility, long revision, int stripe, long stamp) {
            this.visibility = visibility;
            this.revision = revision;
            this.stripe = stripe;
            this.stamp = stamp;
        }

        private boolean valid() {
            return WorkerChunkCache.unchanged(stripe, stamp) && revision == visibility.fabrolia$visibleRevision();
        }

        public @Nullable LevelChunk chunk(int fact) {
            return (known & fact) != 0 ? chunk : null;
        }

        /** A BIOMES or structure result can be a wrapped chunk retained below FULL. */
        public void recordRequest(ServerChunkCache source, long key, int request, LevelChunk value) {
            if (request != FULL && chunk == null) {
                var holder = source.getVisibleChunkIfPresent(key);
                if (holder == null || holder.getChunkIfPresent(ChunkStatus.FULL) != value) return;
            }
            record(request, value);
        }

        /** Only the first observation of each kind writes. Publish the reference before its bits. */
        public synchronized void record(int fact, LevelChunk value) {
            if (!valid()) return;
            if (chunk == null) chunk = value;
            else if (chunk != value) return;
            known |= fact;
        }
    }
}
