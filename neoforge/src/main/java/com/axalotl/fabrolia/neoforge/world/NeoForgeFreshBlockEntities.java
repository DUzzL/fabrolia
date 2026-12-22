package com.axalotl.fabrolia.neoforge.world;

import com.axalotl.fabrolia.common.regions.FreshBlockEntities;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.entity.BlockEntity;

import java.util.List;

/** NeoForge's {@code BlockEntity.onLoad()}, as {@code Level.tickBlockEntities} calls it. */
public final class NeoForgeFreshBlockEntities implements FreshBlockEntities.Hook {

    /** NeoForge's lists on the level ({@code LevelFreshBlockEntitiesMixin}). */
    public interface OwnLists {
        List<BlockEntity> fabrolia$takeFreshBlockEntities();
    }

    @Override
    public boolean loads(BlockEntity blockEntity) {
        return true;
    }

    @Override
    public boolean skips(BlockEntity blockEntity) {
        return blockEntity.isRemoved() || !blockEntity.hasLevel();
    }

    @Override
    public void onLoad(BlockEntity blockEntity) {
        blockEntity.onLoad();
    }

    @Override
    public List<BlockEntity> takeOwnList(ServerLevel level) {
        return ((OwnLists) level).fabrolia$takeFreshBlockEntities();
    }

    @Override
    public void addToOwnList(ServerLevel level, List<BlockEntity> blockEntities) {
        level.addFreshBlockEntities(blockEntities);
    }
}
