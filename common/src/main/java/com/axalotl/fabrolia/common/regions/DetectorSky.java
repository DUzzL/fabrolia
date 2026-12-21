package com.axalotl.fabrolia.common.regions;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.lighting.DataLayerStorageMap;
import net.minecraft.world.level.lighting.LayerLightSectionStorage;
import net.minecraft.world.level.lighting.SkyLightEngine;

/** Owned by one island between its piston events and its block entity pass. */
public final class DetectorSky {
    public interface Engine {
        LayerLightSectionStorage<?> fabrolia$skyStorage();
    }

    public interface Storage {
        DataLayerStorageMap<?> fabrolia$publishedSky();
    }

    // Retain the published copy-on-write map read-only for this unit.
    // Chunk loads can depend on light workers, so leave their queue running.
    private final DataLayerStorageMap<?> published;
    private final Long2IntOpenHashMap columns = new Long2IntOpenHashMap(4);

    DetectorSky(DataLayerStorageMap<?> published) {
        this.published = published;
        columns.defaultReturnValue(Integer.MIN_VALUE);
    }

    static DetectorSky capture(ServerLevel level) {
        var sky = level.getLightEngine().getLayerListener(LightLayer.SKY);
        if (!(sky instanceof SkyLightEngine) || !(sky instanceof Engine engine)
                || !(engine.fabrolia$skyStorage() instanceof Storage storage)) return null;
        return new DetectorSky(storage.fabrolia$publishedSky());
    }

    private static long column(BlockPos pos) {
        return BlockPos.asLong(pos.getX(), 0, pos.getZ());
    }

    void include(List<BlockPos> moved) {
        for (int i = 0; i < moved.size(); i++) {
            BlockPos pos = moved.get(i);
            long key = column(pos);
            if (pos.getY() > columns.get(key)) columns.put(key, pos.getY());
        }
    }

    int read(BlockPos pos, int live) {
        if (columns.get(column(pos)) <= pos.getY()) return live;
        var layer = published.getLayer(SectionPos.asLong(pos));
        if (layer == null) return live;
        return layer.get(SectionPos.sectionRelative(pos.getX()), SectionPos.sectionRelative(pos.getY()),
                SectionPos.sectionRelative(pos.getZ()));
    }
}
