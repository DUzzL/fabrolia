package com.axalotl.fabrolia.compat.client;

import java.util.List;

import com.axalotl.fabrolia.compat.smoke.SingleplayerSmoke;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(NaturalSpawner.class)
public abstract class IslandSpawnObserverMixin {
    @Inject(method = "spawnForChunk", at = @At("RETURN"))
    private static void fabroliaCompat$observeSpawn(ServerLevel level, LevelChunk chunk,
                                                    NaturalSpawner.SpawnState state, List<MobCategory> categories,
                                                    CallbackInfo ci) {
        if (!categories.isEmpty()) {
            SingleplayerSmoke.recordIslandSpawn(level);
        }
    }
}
