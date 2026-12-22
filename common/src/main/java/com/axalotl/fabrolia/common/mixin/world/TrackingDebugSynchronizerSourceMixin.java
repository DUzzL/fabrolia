package com.axalotl.fabrolia.common.mixin.world;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.debug.TrackingDebugSynchronizer;
import net.minecraft.world.level.ChunkPos;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** The sources of one debug renderer: an island registers and drops those of its own mobs and blocks. */
@Mixin(TrackingDebugSynchronizer.SourceSynchronizer.class)
public abstract class TrackingDebugSynchronizerSourceMixin {

    @Shadow @Final @Mutable private Map<ChunkPos, ?> chunkSources;
    @Shadow @Final @Mutable private Map<BlockPos, ?> blockEntitySources;
    @Shadow @Final @Mutable private Map<UUID, ?> entitySources;

    @Inject(method = "<init>", at = @At("TAIL"))
    private void fabrolia$concurrentSources(CallbackInfo ci) {
        this.chunkSources = new ConcurrentHashMap<>();
        this.blockEntitySources = new ConcurrentHashMap<>();
        this.entitySources = new ConcurrentHashMap<>();
    }

    /**
     * Vanilla asserts that the mob of every source is in the level. An island pairs an entity with its
     * viewers a little after it came or left, so a source can outlive its mob.
     */
    @Inject(method = "pollAndSendUpdates", at = @At("HEAD"))
    private void fabrolia$forgetDepartedEntities(ServerLevel level, CallbackInfo ci) {
        this.entitySources.keySet().removeIf(id -> level.getEntity(id) == null);
    }
}
