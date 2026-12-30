package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@Isolated
class RandomChunkPassTest {
    @Test
    void rebuildingTheCellsCannotMoveTheFirstDropToAnotherChunk() throws Exception {
        TickDomainsProductionPathTest.bootstrapMinecraft();
        var first = trace(3, 6, 1, 5);
        var second = trace(5, 1, 6, 3);
        assertEquals(first, second);
        assertEquals(List.of(1, 3, 5, 6), first.stream().map(Drop::chunk).sorted().toList());
        assertNotEquals(first.getFirst().position(), first.getLast().position());
    }

    @Test
    void anExtraNonSpawningEdgeChunkCannotReorderTheSuccessfulPacks() throws Exception {
        TickDomainsProductionPathTest.bootstrapMinecraft();
        var main = new ArrayList<LevelChunk>();
        for (int x = -8; x <= 8; x++) {
            var chunk = TestUnsafe.allocate(Chunk.class);
            chunk.pos = new ChunkPos(x, 1);
            main.add(chunk);
        }
        var subset = new ArrayList<>(main);
        var edge = subset.removeLast();
        SpawnProbe.shuffle(main, 341);
        SpawnProbe.shuffle(subset, 341);
        main.remove(edge);
        assertEquals(subset, main);
    }

    private static List<Drop> trace(int... xs) throws Exception {
        var task = new FutureTask<>(() -> {
            var level = TestUnsafe.allocate(Terrain.class);
            level.drops = new ArrayList<>();
            var phase = new CrowdRandom.Phase(new LegacyRandomSource(9), new LegacyRandomSource(13), 21, 33);
            var pass = new RandomChunkPass(level, 3, phase);
            for (int x : xs) {
                var chunk = TestUnsafe.allocate(Chunk.class);
                chunk.pos = new ChunkPos(x, 1);
                pass.accept(chunk);
            }
            var worker = (RegionWorkerThread) Thread.currentThread();
            int previous = worker.randomTickValue;
            pass.finish();
            assertEquals(previous, worker.randomTickValue);
            return level.drops;
        });
        new RegionWorkerThread(task, "random-chunk-order").start();
        return task.get(5, TimeUnit.SECONDS);
    }

    private record Drop(int chunk, int position) {}

    private static final class Chunk extends LevelChunk {
        ChunkPos pos;
        private Chunk() { super(null, new ChunkPos(0, 0)); }
        @Override public ChunkPos getPos() { return pos; }
    }

    private static final class Terrain extends ServerLevel {
        List<Drop> drops;
        private Terrain() { super(null, null, null, null, null, null, null, false); }
        @Override public void tickChunk(LevelChunk chunk, int speed) {
            drops.add(new Drop(chunk.getPos().x(), ((RegionWorkerThread) Thread.currentThread()).randomTickValue));
        }
    }
}
