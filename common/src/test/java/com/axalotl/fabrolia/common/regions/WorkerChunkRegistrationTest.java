package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.mixin.server.ServerChunkCacheMixin;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkResult;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.ticks.LevelChunkTicks;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReferenceArray;

import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.allocate;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.method;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.set;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

class WorkerChunkRegistrationTest {
    @Test
    void modernFixFullFutureIsNotAWorkerHitUntilTheChunksOwnTicksAreInstalled() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var level = TickDomainsProductionPathTest.TestLevel.alloc();
        var lane = new TickDomainsProductionPathTest.TestLevelTicks<Fluid>();
        level.fabricatedFluidTicks = lane;
        var ticks = new LevelChunkTicks<Fluid>();
        var pos = new ChunkPos(3, 0);
        LevelChunk chunk = allocate(LevelChunk.class);
        set(LevelChunk.class, chunk, "level", level);
        set(LevelChunk.class, chunk, "fluidTicks", ticks);
        set(ChunkAccess.class, chunk, "chunkPos", pos);

        ChunkHolder holder = allocate(ChunkHolder.class);
        var full = ChunkStatus.FULL;
        var futures = new AtomicReferenceArray<>(full.getIndex() + 1);
        futures.set(full.getIndex(), CompletableFuture.completedFuture(ChunkResult.of(chunk)));
        set(GenerationChunkHolder.class, holder, "futures", futures);
        set(GenerationChunkHolder.class, holder, "highestAllowedStatus", full);
        set(ChunkHolder.class, holder, "tickingChunkFuture", new CompletableFuture<>());

        var check = new FutureTask<Void>(() -> {
            for (String name : new String[]{"fabrolia$extractReady", "fabrolia$extractCompleted"}) {
                var probe = method(ServerChunkCacheMixin.class, name, ChunkHolder.class, ChunkStatus.class);
                assertSame(chunk, probe.invoke(null, holder, full), "without ModernFix the holder is enough");
            }

            var checked = method(ServerChunkCacheMixin.class, "fabrolia$registeredChunk", ChunkAccess.class, ChunkStatus.class);
            assertNull(checked.invoke(null, chunk, full));
            lane.containers.put(pos.pack(), new LevelChunkTicks<>());
            assertNull(checked.invoke(null, chunk, full), "previous occupant at the same position");
            lane.containers.put(pos.pack(), ticks);
            assertSame(chunk, checked.invoke(null, chunk, full));
            return null;
        });
        new RegionWorkerThread(check, "registration").start();
        check.get(5, TimeUnit.SECONDS);
    }
}
