package com.axalotl.fabrolia.fabric.mixin.perplayer;

import net.minecraft.server.level.ChunkMap;
import net.minecraft.world.level.LocalMobCapCalculator;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(LocalMobCapCalculator.class)
public interface LocalCapAccess {
    @Accessor("chunkMap") ChunkMap perplayerspawns$chunkMap();
}
