package com.axalotl.fabrolia.fabric.mixin.perplayer;

import com.axalotl.fabrolia.common.regions.LevelAccess;
import com.axalotl.fabrolia.fabric.spawn.PerPlayerCounts;
import com.axalotl.fabrolia.fabric.spawn.SpawnAttempt;
import dev.lambdacraft.perplayerspawns.access.ServerChunkCacheMixinAccess;
import dev.lambdacraft.perplayerspawns.access.SpawnStateAccess;
import dev.lambdacraft.perplayerspawns.util.PlayerMobCountMap;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LocalMobCapCalculator;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.chunk.ChunkAccess;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(NaturalSpawner.SpawnState.class)
abstract class SpawnStateMixin implements SpawnStateAccess {
    @Shadow @Final private LocalMobCapCalculator localMobCapCalculator;
    @Unique private PerPlayerCounts fabrolia$playerCounts;

    // Neither the pre-filter probe nor island states visit Main's tickChunks assignment.
    @Inject(method = "<init>", at = @At("RETURN"))
    private void fabrolia$bindCounts(CallbackInfo ci) {
        var map = ((LocalCapAccess) localMobCapCalculator).perplayerspawns$chunkMap();
        fabrolia$playerCounts = PerPlayerCounts.of(((LevelAccess) map).fabrolia$level());
    }

    @Override public void fabric_per_player_spawns$setChunkManager(ServerChunkCacheMixinAccess manager) {
        fabrolia$playerCounts = ((PerPlayerCounts.Source) manager).fabrolia$playerCounts();
    }

    @Override public PlayerMobCountMap fabric_per_player_spawns$getPlayerMobCountMap() {
        return fabrolia$playerCounts;
    }

    @Override public void fabric_per_player_spawns$incrementPlayerMobCount(ServerPlayer player, MobCategory group) {
        fabrolia$playerCounts.incrementPlayerMobCount(player, group);
    }

    @Override public boolean fabric_per_player_spawns$isAboveChunkCap(MobCategory group, ChunkPos chunk) {
        return fabrolia$full(group, chunk.pack());
    }

    @Unique private boolean fabrolia$full(MobCategory category, long key) {
        return fabrolia$playerCounts.caps.full(key, category.ordinal(), category.getMaxInstancesPerChunk());
    }

    @Inject(method = "canSpawn", at = @At("HEAD"), cancellable = true)
    private void fabrolia$checkPlayerCaps(EntityType<?> type, Level level, BlockPos pos, ChunkAccess chunk,
                                           CallbackInfoReturnable<Boolean> cir) {
        if (fabrolia$full(type.getCategory(), ChunkPos.pack(pos))) cir.setReturnValue(false);
        else SpawnAttempt.checked(fabrolia$playerCounts.caps);
    }
}
