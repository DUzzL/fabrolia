package com.axalotl.fabrolia.common.regions;

import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.allocate;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.set;
import static org.junit.jupiter.api.Assertions.*;

class ChunkPromotionScopeTest {
    @BeforeAll static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static LevelChunk chunk(ServerLevel level, ChunkPos pos) throws Exception {
        var chunk = allocate(LevelChunk.class);
        set(LevelChunk.class, chunk, "level", level);
        set(ChunkAccess.class, chunk, "chunkPos", pos);
        return chunk;
    }

    @Test void unfinishedChunkIsVisibleOnlyToItsOwnLoaderAndDimension() throws Exception {
        ServerLevel level = allocate(ServerLevel.class);
        ServerLevel other = allocate(ServerLevel.class);
        ChunkPos pos = new ChunkPos(-16, 23);
        LevelChunk chunk = chunk(level, pos);
        try (var worker = Executors.newSingleThreadExecutor();
             var scope = new ChunkPromotionScope(level, pos.pack())) {
            assertNull(ChunkPromotionScope.lookup(level, pos.pack()));
            ChunkPromotionScope.exposeToOwner(chunk);
            assertSame(chunk, ChunkPromotionScope.lookup(level, pos.pack()));
            assertNull(ChunkPromotionScope.lookup(other, pos.pack()));
            assertNull(ChunkPromotionScope.lookup(level, pos.pack() + 1));
            assertNull(worker.submit(() -> ChunkPromotionScope.lookup(level, pos.pack())).get(5, TimeUnit.SECONDS));
        }
        assertNull(ChunkPromotionScope.lookup(level, pos.pack()));
    }

    @Test void failedNestedLoadRestoresOnlyItsParent() throws Exception {
        ServerLevel level = allocate(ServerLevel.class);
        ChunkPos home = new ChunkPos(1, 3);
        ChunkPos neighbor = new ChunkPos(2, 3);
        var outer = chunk(level, home);
        var inner = chunk(level, neighbor);
        var failed = new IllegalStateException("post-load failed");
        try (var scope = new ChunkPromotionScope(level, home.pack())) {
            ChunkPromotionScope.exposeToOwner(outer);
            assertSame(failed, assertThrows(IllegalStateException.class, () -> {
                try (var nested = new ChunkPromotionScope(level, neighbor.pack())) {
                    ChunkPromotionScope.exposeToOwner(inner);
                    assertSame(inner, ChunkPromotionScope.lookup(level, neighbor.pack()));
                    assertSame(outer, ChunkPromotionScope.lookup(level, home.pack()));
                    throw failed;
                }
            }));
            assertNull(ChunkPromotionScope.lookup(level, neighbor.pack()));
            assertSame(outer, ChunkPromotionScope.lookup(level, home.pack()));
        }
    }
}
