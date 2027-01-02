package com.axalotl.fabrolia.common.regions;

import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ChunkResult;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicReferenceArray;

import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.allocate;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.set;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

@Isolated
class IslandChunksTest {
    private static final long LEFT = ChunkPos.pack(-1, 1), RIGHT = ChunkPos.pack(3, 1);
    private static final long KEY = ChunkPos.pack(-1, 4);

    @BeforeAll
    static void bootstrap() {
        TickDomainsProductionPathTest.bootstrapMinecraft();
    }

    @Test
    void theSameLoadedObjectCanLoseCheckedFullBeforeItStopsTicking() throws Exception {
        var f = new Fixture();
        var owner = f.owner(LEFT);
        assertNull(f.read(owner, () -> IslandChunks.checked(f.source, KEY)));
        var chunk = allocate(LevelChunk.class);
        var pending = new CompletableFuture<ChunkResult<ChunkAccess>>();
        var holder = f.install(pending, chunk);
        assertSame(chunk, f.ticking(owner));
        assertFalse(f.full(owner));
        pending.complete(ChunkResult.of(chunk));
        assertTrue(f.full(owner));
        var armed = f.column(owner, KEY);
        WorkerChunkCache.beginTransition(KEY);
        try {
            assertNull(f.column(owner, KEY));
            assertTrue(f.full(owner));
            set(GenerationChunkHolder.class, holder, "highestAllowedStatus", ChunkStatus.EMPTY);
            assertFalse(f.full(owner));
            assertSame(chunk, f.ticking(owner));
            set(ChunkHolder.class, holder, "tickingChunkFuture", new CompletableFuture<>());
            assertNull(f.ticking(owner));
        } finally {
            WorkerChunkCache.endTransition(KEY);
        }
        armed.record(IslandChunks.NOW, chunk);
        assertNull(f.column(owner, KEY).chunk(IslandChunks.NOW));
        assertFalse(f.full(owner));
        WorkerChunkCache.beginTransition(KEY);
        try {
            set(GenerationChunkHolder.class, holder, "highestAllowedStatus", ChunkStatus.FULL);
            assertSame(chunk, f.read(owner, () -> IslandChunks.checked(f.source, KEY)));
            assertNull(f.ticking(owner));
        } finally {
            WorkerChunkCache.endTransition(KEY);
        }
        assertTrue(f.full(owner));
        assertNull(f.ticking(owner));
    }

    @Test
    void aDependencyCanLoseItsTargetWithoutChangingTheManagedTicketOrCurrentStatus() throws Exception {
        var f = new Fixture();
        var owner = f.owner(LEFT);
        var chunk = allocate(LevelChunk.class);
        var holder = allocate(DependencyHolder.class);
        f.install(holder, CompletableFuture.completedFuture(ChunkResult.of(chunk)), chunk);
        set(ChunkHolder.class, holder, "ticketLevel", ChunkLevel.byStatus(ChunkStatus.FULL) + 1);
        assertTrue(f.full(owner));
        set(GenerationChunkHolder.class, holder, "highestAllowedStatus", ChunkStatus.EMPTY);
        assertFalse(f.full(owner));
        assertSame(chunk, f.ticking(owner), "the block-ticking status has not changed yet");
    }

    private static final class DependencyHolder extends ChunkHolder implements IslandChunks.ManagedHolder {
        private DependencyHolder() { super(null, 0, null, null, null, null); }
    }

    @Test
    void replacementAndUnloadInvalidateEvenWithoutAHolderStatusCallback() throws Exception {
        var f = new Fixture();
        var owner = f.owner(LEFT);
        var first = allocate(LevelChunk.class);
        var next = allocate(LevelChunk.class);
        f.install(CompletableFuture.completedFuture(ChunkResult.of(first)), first);
        assertSame(first, f.ticking(owner));
        var stale = f.column(owner, KEY);
        f.revision++;
        assertNull(f.column(owner, KEY));
        assertSame(first, f.ticking(owner));
        f.install(CompletableFuture.completedFuture(ChunkResult.of(next)), next);
        assertSame(next, f.ticking(owner));
        f.revision++;
        stale.record(IslandChunks.CHECKED, first);
        assertSame(next, f.read(owner, () -> IslandChunks.checked(f.source, KEY)));
        assertSame(next, f.ticking(owner));
        f.revision++;
        f.visible.remove(KEY);
        assertNull(f.ticking(owner));
        f.revision++;
        assertFalse(f.full(owner));
        assertNull(f.ticking(owner));
    }

    @Test
    void mergeSplitAndRetirementCannotAnswerForAnOldOwnerOrAHole() throws Exception {
        var f = new Fixture();
        var left = f.owner(LEFT);
        var right = f.owner(RIGHT);
        long far = ChunkPos.pack(12, 5);
        assertNull(f.column(left, far));
        f.column(right, far).confirm(IslandChunks.PRESENT);
        f.registry.applyRebuildCells(List.of(LongArrayList.of(LEFT, RIGHT, ChunkPos.pack(1, 1))), 2);
        assertNull(f.column(right, far));
        assertNull(f.column(left, KEY));
        var joined = f.owner(LEFT);
        assertFalse(f.column(joined, far).has(IslandChunks.PRESENT));
        assertNull(f.column(joined, ChunkPos.pack(0, 4)));
        assertNull(f.column(joined, ChunkPos.pack(-5, 4)));
        assertNull(f.column(joined, ChunkPos.pack(16, 4)));
        f.column(joined, far).confirm(IslandChunks.PRESENT);
        f.registry.applyRebuildCells(List.of(LongArrayList.of(LEFT), LongArrayList.of(RIGHT)), 3);
        assertNull(f.column(joined, far));
        assertNull(f.column(f.owner(LEFT), far));
        var split = f.owner(RIGHT);
        assertFalse(f.column(split, far).has(IslandChunks.PRESENT));
        f.registry.applyRebuildCells(List.of(), 4);
        assertNull(f.column(split, far));
        assertNull(f.column(joined, KEY));
    }

    @Test
    void aCrossDimensionLoadMustNotBorrowTheSourcesSuccessfulRead() throws Exception {
        var f = new Fixture();
        var owner = f.owner(LEFT);
        var destination = new Fixture();
        var other = destination.owner(LEFT);
        var original = allocate(LevelChunk.class);
        var arrival = allocate(LevelChunk.class);
        f.install(CompletableFuture.completedFuture(ChunkResult.of(original)), original);
        assertSame(original, f.ticking(owner));
        assertNull(IslandChunks.current(f.source), "Main never borrows the worker view");
        assertNull(destination.ticking(owner));
        var loading = new CompletableFuture<ChunkResult<ChunkAccess>>();
        destination.install(loading, arrival);
        assertFalse(destination.full(owner));
        assertFalse(destination.full(other));
        loading.complete(ChunkResult.of(arrival));
        assertSame(arrival, destination.read(owner, () -> IslandChunks.checked(destination.source, KEY)));
        assertSame(arrival, destination.ticking(other));
        assertSame(original, f.ticking(owner));
        assertNull(f.column(owner, ChunkPos.pack(10000, 4)));
    }

    @Test
    void deferredRequestsAreIndependentAndAnOverlappingWriteRevokesAllAnswers() throws Exception {
        var f = new Fixture();
        var owner = f.owner(LEFT);
        var chunk = allocate(LevelChunk.class);
        var column = f.column(owner, KEY);
        var cache = new WorkerChunkCache();
        int full = IslandChunks.request(ChunkStatus.FULL), biome = IslandChunks.request(ChunkStatus.BIOMES);
        column.recordRequest(f.source, KEY, biome, chunk);
        assertNull(column.chunk(biome), "a retained imposter below FULL cannot seed the table");
        cache.armColumn(f.source, -1, 4, column, full);
        cache.captureShortcut(f.source, -1, 4, ChunkStatus.FULL, chunk);
        assertSame(chunk, column.chunk(full));
        assertNull(column.chunk(biome));
        assertNull(column.chunk(IslandChunks.CHECKED));
        column.recordEntityState(true, Boolean.TRUE);
        cache.armColumn(f.source, -1, 4, column, biome);
        WorkerChunkCache.beginTransition(KEY);
        try {
            WorkerChunkCache.beginTransition(KEY);
            WorkerChunkCache.endTransition(KEY);
            assertNull(f.column(owner, KEY));
        } finally {
            WorkerChunkCache.endTransition(KEY);
        }
        cache.captureShortcut(f.source, -1, 4, ChunkStatus.BIOMES, chunk);
        var fresh = f.column(owner, KEY);
        assertNull(fresh.chunk(biome));
        assertNull(fresh.chunk(full));
        assertNull(fresh.entityState(true));
    }

    private static final class Fixture {
        final IslandRegistry registry = new IslandRegistry();
        final ServerChunkCache source = allocate(ServerChunkCache.class);
        final Long2ObjectLinkedOpenHashMap<ChunkHolder> visible = new Long2ObjectLinkedOpenHashMap<>();
        volatile long revision;

        Fixture() throws Exception {
            registry.applyRebuildCells(List.of(LongArrayList.of(LEFT), LongArrayList.of(RIGHT)), 1);
            var map = allocate(ChunkMap.class);
            set(ServerChunkCache.class, source, "chunkMap", map);
            set(ChunkMap.class, map, "visibleChunkMap", visible);
        }

        EpochDomain owner(long key) {
            var island = registry.byCell(key);
            island.domain.chunks = IslandChunks.build(source, () -> revision, island.cells, 2);
            return island.domain;
        }

        ChunkHolder install(CompletableFuture<ChunkResult<ChunkAccess>> full, LevelChunk ticking) throws Exception {
            return install(allocate(ChunkHolder.class), full, ticking);
        }

        ChunkHolder install(ChunkHolder holder, CompletableFuture<ChunkResult<ChunkAccess>> full, LevelChunk ticking)
                throws Exception {
            var futures = new AtomicReferenceArray<>(ChunkStatus.FULL.getIndex() + 1);
            futures.set(ChunkStatus.FULL.getIndex(), full);
            set(GenerationChunkHolder.class, holder, "futures", futures);
            set(GenerationChunkHolder.class, holder, "highestAllowedStatus", ChunkStatus.FULL);
            set(ChunkHolder.class, holder, "tickingChunkFuture", CompletableFuture.completedFuture(ChunkResult.of(ticking)));
            visible.put(KEY, holder);
            return holder;
        }

        boolean full(EpochDomain domain) throws Exception {
            return read(domain, () -> RegionizedServer.fabrolia$ownChunkFull(source, KEY));
        }

        LevelChunk ticking(EpochDomain domain) throws Exception {
            return read(domain, () -> IslandChunks.ticking(source, KEY, null, 0, null));
        }

        IslandChunks.Column column(EpochDomain domain, long key) throws Exception {
            return read(domain, () -> IslandChunks.at(source, ChunkPos.getX(key), ChunkPos.getZ(key)));
        }

        <T> T read(EpochDomain domain, Callable<T> call) throws Exception {
            var task = new FutureTask<>(call);
            var worker = new RegionWorkerThread(task, "chunk-reader");
            worker.currentDomain = domain;
            worker.start();
            return task.get(5, SECONDS);
        }
    }
}
