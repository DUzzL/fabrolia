package com.axalotl.fabrolia.common.regions;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class BlockTickPositionsTest {
    @Test
    void fullAndSparseMasksRetainSimulationOrderAcrossPagesAndMapGrowth() {
        var levels = new CompletedChunkLevels.Builder((byte) 33);
        for (int z = -65; z <= 65; z++) {
            for (int x = -65; x <= 65; x++) {
                if (x < 0 || (x + z) % 3 != 0) levels.set(ChunkPos.pack(x, z), (byte) 30);
            }
        }
        var wave = new LongArrayList();
        levels.publish().forEach(level -> level < 32, wave::add);
        compare(3, wave);
        compare(4, wave);
    }

    @Test
    void duplicatesBacktrackingAndSignBitsSurviveNonstandardSources() {
        var wave = new LongArrayList();
        for (int i = 0; i < 8; i++) {
            wave.add(ChunkPos.pack(-8 + i, -1));
            wave.add(ChunkPos.pack(i, 7));
        }
        wave.add(ChunkPos.pack(-1, -1));
        wave.add(ChunkPos.pack(0, 0));
        wave.add(ChunkPos.pack(7, 7));
        wave.add(ChunkPos.pack(Integer.MIN_VALUE, Integer.MAX_VALUE));
        wave.add(ChunkPos.pack(0, Integer.MIN_VALUE));
        compare(3, wave);
        compare(0, wave);
    }

    private static void compare(int shift, LongArrayList wave) {
        var grid = new RegionGrid(shift);
        var expected = new Long2ObjectOpenHashMap<LongArrayList>(64);
        var actual = new BlockTickPositions(grid);
        for (var it = wave.iterator(); it.hasNext();) {
            long pos = it.nextLong();
            expected.computeIfAbsent(grid.keyFor(pos), ignored -> new LongArrayList()).add(pos);
            actual.accept(pos);
        }
        var groups = expected.long2ObjectEntrySet().iterator();
        for (var entry : actual.entries()) {
            var group = groups.next();
            assertEquals(group.getLongKey(), entry.getLongKey());
            var visited = new LongArrayList();
            entry.getValue().forEach(visited::add);
            assertEquals(group.getValue(), visited);
            assertEquals(visited.size(), entry.getValue().size());
        }
        assertFalse(groups.hasNext());
    }
}
