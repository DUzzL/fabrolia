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
    @Unique private volatile PerPlayerCounts fabrolia$playerCounts;
    @Unique private volatile PerPlayerCounts.StateView fabrolia$countsView;

    // Neither the pre-filter probe nor island states visit Main's tickChunks assignment.
    @Inject(method = "<init>", at = @At("RETURN"))
    private void fabrolia$bindCounts(CallbackInfo ci) {
        var map = ((LocalCapAccess) localMobCapCalculator).perplayerspawns$chunkMap();
        fabrolia$playerCounts = PerPlayerCounts.of(((LevelAccess) map).fabrolia$level());
    }

    @Override public synchronized void fabric_per_player_spawns$setChunkManager(ServerChunkCacheMixinAccess manager) {
        PerPlayerCounts next = ((PerPlayerCounts.Source) manager).fabrolia$playerCounts();
        if (fabrolia$countsView != null) fabrolia$countsView.bind(next);
        fabrolia$playerCounts = next;
    }

    @Override public synchronized PlayerMobCountMap fabric_per_player_spawns$getPlayerMobCountMap() {
        if (fabrolia$countsView == null) {
            fabrolia$countsView = new PerPlayerCounts.StateView(fabrolia$playerCounts);
        }
        return fabrolia$countsView;
    }

    @Override public void fabric_per_player_spawns$incrementPlayerMobCount(ServerPlayer player, MobCategory group) {
        fabric_per_player_spawns$getPlayerMobCountMap().incrementPlayerMobCount(player, group);
    }

    @Override public boolean fabric_per_player_spawns$isAboveChunkCap(MobCategory group, ChunkPos chunk) {
        var view = fabrolia$countsView;
        return view == null ? fabrolia$playerCounts.full(group, chunk.pack()) : view.full(group, chunk.pack());
    }

    @Inject(method = "canSpawn", at = @At("HEAD"), cancellable = true)
    private void fabrolia$checkPlayerCaps(EntityType<?> type, Level level, BlockPos pos, ChunkAccess chunk,
                                           CallbackInfoReturnable<Boolean> cir) {
        long key = ChunkPos.pack(pos);
        MobCategory group = type.getCategory();
        var view = fabrolia$countsView;
        if (view == null ? fabrolia$playerCounts.full(group, key) : view.full(group, key)) {
            cir.setReturnValue(false);
        } else if (view != null) {
            SpawnAttempt.checked(level, type, key, view);
        }
    }
}
