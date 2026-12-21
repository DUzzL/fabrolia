package com.axalotl.fabrolia.common.regions;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.lighting.DataLayerStorageMap;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DetectorSkyTest {
    private static final class Layers extends DataLayerStorageMap<Layers> {
        Layers() { super(new Long2ObjectOpenHashMap<>()); }
        @Override public Layers copy() {
            var next = new Layers();
            next.map.putAll(map);
            return next;
        }
    }

    @Test void publishedSkySurvivesCopyOnWriteAndNextWindowSeesTheUpdate() {
        var pos = new BlockPos(-17, -2, 47);
        long key = SectionPos.asLong(pos);
        var updating = new Layers();
        var data = new DataLayer(4);
        data.set(15, 14, 15, 14);
        updating.setLayer(key, data);
        var published = updating.copy();
        published.disableCache();
        var before = new DetectorSky(published);
        before.include(List.of(pos.above(20)));
        updating.copyDataLayer(key).set(15, 14, 15, 15);
        assertEquals(14, before.read(pos, 15));
        var after = new DetectorSky(updating.copy());
        after.include(List.of(pos.above()));
        assertEquals(15, after.read(pos, 15));
    }

    @Test void missingLayerAndUnrelatedColumnsKeepLiveBrightness() {
        var pos = new BlockPos(2, 64, 7);
        var map = new Layers();
        map.setLayer(SectionPos.asLong(pos), new DataLayer(12));
        var sample = new DetectorSky(map);
        assertEquals(15, sample.read(pos, 15));
        sample.include(List.of(pos.above(4), pos.above(2)));
        assertEquals(12, sample.read(pos.above(3), 14));
        assertEquals(14, sample.read(pos.above(4), 14));
        assertEquals(15, sample.read(pos.east(), 15));
        assertEquals(13, sample.read(pos.below(16), 13));
    }
}
