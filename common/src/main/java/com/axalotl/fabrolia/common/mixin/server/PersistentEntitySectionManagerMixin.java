package com.axalotl.fabrolia.common.mixin.server;

import com.axalotl.fabrolia.api.fastutil.Long2IntConcurrentHashMap;
import com.axalotl.fabrolia.api.fastutil.Long2ObjectConcurrentHashMap;
import com.axalotl.fabrolia.common.mixin.entity.EntityLevelCallbackAccessor;
import com.axalotl.fabrolia.common.parallelised.utils.LoadedPearlIndexAccess;
import com.axalotl.fabrolia.common.parallelised.utils.PearlSectionMembershipAccess;
import com.axalotl.fabrolia.common.parallelised.utils.SpawnIndex;
import com.axalotl.fabrolia.common.parallelised.utils.TickingChunksAccess;
import com.axalotl.fabrolia.common.regions.IslandChunks;
import com.axalotl.fabrolia.common.regions.IslandFunctionHead;
import com.axalotl.fabrolia.common.regions.NewlyTickingChunks;
import com.axalotl.fabrolia.common.regions.RegionWorkerThread;
import com.axalotl.fabrolia.common.regions.RestingEntities;
import com.axalotl.fabrolia.common.regions.WorkerChunkCache;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.longs.LongSets;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownEnderpearl;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntityInLevelCallback;
import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import net.minecraft.world.level.entity.Visibility;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

@SuppressWarnings({"rawtypes", "unchecked"})
@Mixin(PersistentEntitySectionManager.class)
public abstract class PersistentEntitySectionManagerMixin<T extends EntityAccess> implements AutoCloseable,
        SpawnIndex.ManagerBinding,
        RestingEntities.Manager,
        TickingChunksAccess,
        LoadedPearlIndexAccess,
        NewlyTickingChunks.EntitySink {

    @Unique private volatile ServerLevel fabrolia$spawnIndexLevel;
    @Unique private volatile NewlyTickingChunks fabrolia$newlyTicking;

    @Override
    public void fabrolia$bindSpawnIndex(ServerLevel level) {
        this.fabrolia$spawnIndexLevel = level;
    }

    @Override
    public void fabrolia$setNewlyTickingChunks(NewlyTickingChunks chunks) {
        this.fabrolia$newlyTicking = chunks;
    }

    /** Stamp the chunk before entity-loaded status becomes visible to island block-entity passes: vanilla loads
     *  entities after its block-entity phase, so this tick's island pass must not tick the chunk yet. */
    @WrapOperation(method = "processPendingLoads", at = @At(value = "INVOKE",
            target = "Lit/unimi/dsi/fastutil/longs/Long2ObjectMap;put(JLjava/lang/Object;)Ljava/lang/Object;"),
            require = 1, allow = 1)
    private Object fabrolia$stampEntitiesLoaded(
            Long2ObjectMap map, long chunkKey, Object status, Operation<Object> original) {
        NewlyTickingChunks stamps = this.fabrolia$newlyTicking;
        if (stamps != null && map.get(chunkKey) != status) stamps.entered(chunkKey);
        return fabrolia$putEntityState(map, chunkKey, status, original);
    }

    @WrapOperation(method = {"requestChunkLoad",
            "updateChunkStatus(Lnet/minecraft/world/level/ChunkPos;Lnet/minecraft/world/level/entity/Visibility;)V"},
            at = @At(value = "INVOKE",
                    target = "Lit/unimi/dsi/fastutil/longs/Long2ObjectMap;put(JLjava/lang/Object;)Ljava/lang/Object;"),
            require = 2, allow = 2)
    private Object fabrolia$writeEntityState(
            Long2ObjectMap map, long chunkKey, Object status, Operation<Object> original) {
        return fabrolia$putEntityState(map, chunkKey, status, original);
    }

    @Unique
    private static Object fabrolia$putEntityState(
            Long2ObjectMap map, long chunkKey, Object status, Operation<Object> original) {
        WorkerChunkCache.beginTransition(chunkKey);
        try {
            return original.call(map, chunkKey, status);
        } finally {
            WorkerChunkCache.endTransition(chunkKey);
        }
    }

    @WrapOperation(method = {"processChunkUnload",
            "updateChunkStatus(Lnet/minecraft/world/level/ChunkPos;Lnet/minecraft/world/level/entity/Visibility;)V"},
            at = @At(value = "INVOKE",
                    target = "Lit/unimi/dsi/fastutil/longs/Long2ObjectMap;remove(J)Ljava/lang/Object;"),
            require = 2, allow = 2)
    private Object fabrolia$removeEntityState(Long2ObjectMap map, long key, Operation<Object> original) {
        WorkerChunkCache.beginTransition(key);
        try {
            return original.call(map, key);
        } finally {
            WorkerChunkCache.endTransition(key);
        }
    }

    @WrapOperation(method = {"areEntitiesLoaded", "canPositionTick(Lnet/minecraft/core/BlockPos;)Z",
            "canPositionTick(Lnet/minecraft/world/level/ChunkPos;)Z"}, at = @At(value = "INVOKE",
            target = "Lit/unimi/dsi/fastutil/longs/Long2ObjectMap;get(J)Ljava/lang/Object;"), require = 3, allow = 3)
    private Object fabrolia$readEntityState(Long2ObjectMap map, long key, Operation<Object> original) {
        if (!(Thread.currentThread() instanceof RegionWorkerThread)) return original.call(map, key);
        ServerLevel level = this.fabrolia$spawnIndexLevel;
        var table = level == null ? null : IslandChunks.current(level.getChunkSource());
        var column = table == null ? null : table.column(key);
        if (column == null) return original.call(map, key);
        boolean load = map == this.chunkLoadStatuses;
        Object state = column.entityState(load);
        if (state != null) return state;
        state = original.call(map, key);
        column.recordEntityState(load, state);
        return state;
    }

    @Mutable @Shadow @Final private Long2ObjectMap<Visibility> chunkVisibility;
    @Mutable @Shadow @Final private Long2ObjectMap chunkLoadStatuses;
    @Mutable @Shadow @Final private Set<UUID> knownUuids;
    @Mutable @Shadow @Final private LongSet chunksToUnload;
    @Shadow @Final public EntitySectionStorage<T> sectionStorage;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void fabrolia$replaceMaps(CallbackInfo ci) {
        // Explicit ctor init: do not depend on Mixin merging instance initializers for @Unique fields.
        this.fabrolia$tickingChunks = new Long2IntConcurrentHashMap();
        this.fabrolia$loadedPearls = new ConcurrentHashMap<>();

        Long2ObjectConcurrentHashMap<Visibility> concurrentVisibility = new Long2ObjectConcurrentHashMap<>();
        concurrentVisibility.defaultReturnValue(Visibility.HIDDEN);
        concurrentVisibility.putAll(this.chunkVisibility);
        this.chunkVisibility = concurrentVisibility;
        this.sectionStorage.intialSectionVisibility = concurrentVisibility;

        Long2ObjectConcurrentHashMap concurrentStatuses = new Long2ObjectConcurrentHashMap();
        concurrentStatuses.defaultReturnValue(this.chunkLoadStatuses.defaultReturnValue());
        concurrentStatuses.putAll(this.chunkLoadStatuses);
        this.chunkLoadStatuses = concurrentStatuses;

        Set<UUID> concurrentUuids = ConcurrentHashMap.newKeySet();
        concurrentUuids.addAll(this.knownUuids);
        this.knownUuids = concurrentUuids;

        this.chunksToUnload = LongSets.synchronize(new LongOpenHashSet(this.chunksToUnload));
    }

    /** Incremental mirror of entity-TICKING chunks, maintained in updateChunkStatus. */
    @Unique private Long2IntConcurrentHashMap fabrolia$tickingChunks;

    /** Includes HIDDEN-but-loaded pearls from successful PESM add through Callback.onRemove. */
    @Unique private ConcurrentHashMap<UUID, ThrownEnderpearl> fabrolia$loadedPearls;

    @Override
    public Long2IntConcurrentHashMap fabrolia$tickingChunks() {
        return fabrolia$tickingChunks;
    }

    @Override
    @SuppressWarnings("unchecked")
    public EntitySectionStorage<EntityAccess> fabrolia$sectionStorage() {
        return (EntitySectionStorage<EntityAccess>) this.sectionStorage;
    }

    @Override
    public ThrownEnderpearl fabrolia$loadedPearl(UUID uuid) {
        var pearl = fabrolia$loadedPearls.get(uuid);
        if (pearl == null) return null;
        if (pearl.isRemoved()) {
            fabrolia$loadedPearls.remove(uuid, pearl);
            return null;
        }
        // Validate against Callback residency (C2ME can drop a section without every callback).
        EntityInLevelCallback callback = ((EntityLevelCallbackAccessor) (Object) pearl).fabrolia$getLevelCallback();
        return callback instanceof PearlSectionMembershipAccess access
                && access.fabrolia$isResidentPearl((PersistentEntitySectionManager<?>) (Object) this, pearl)
                ? pearl : null;
    }

    @Override
    public void fabrolia$forEachResidentPearl(Consumer<ThrownEnderpearl> action) {
        for (var candidate : fabrolia$loadedPearls.values()) {
            if (candidate == null || candidate.isRemoved()) continue;
            if (fabrolia$loadedPearl(candidate.getUUID()) == candidate) action.accept(candidate);
        }
    }

    @Override
    public boolean fabrolia$hasLoadedPearlInChunk(long packedChunkPos) {
        // Non-strict check before ticket expiry: avoid false negative while pearl is mid-section-move.
        for (var pearl : fabrolia$loadedPearls.values()) {
            if (pearl != null && !pearl.isRemoved() && pearl.chunkPosition().pack() == packedChunkPos) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void fabrolia$indexLoadedPearl(ThrownEnderpearl pearl) {
        fabrolia$loadedPearls.put(pearl.getUUID(), pearl);
    }

    @Override
    public void fabrolia$unindexLoadedPearl(ThrownEnderpearl pearl) {
        fabrolia$loadedPearls.remove(pearl.getUUID(), pearl);
    }

    @WrapMethod(method = "updateChunkStatus(Lnet/minecraft/world/level/ChunkPos;Lnet/minecraft/world/level/entity/Visibility;)V")
    private void fabrolia$trackTickingChunks(ChunkPos pos, Visibility vis, Operation<Void> original) {
        original.call(pos, vis);
        long key = pos.pack();
        if (vis != null && vis.isTicking()) fabrolia$tickingChunks.put(key, 1);
        else fabrolia$tickingChunks.remove(key);
    }

    @WrapMethod(method = "getEffectiveStatus")
    private static <T extends EntityAccess> Visibility getEffectiveStatus(T entity, Visibility status, Operation<Visibility> original) {
        Visibility result = original.call(entity, status);
        if (result == null) {
            return entity.isAlwaysTicking() ? Visibility.TICKING : Visibility.TRACKED;
        }
        return result;
    }

    /** Feeds {@link #fabrolia$loadedPearls} on a successful add. */
    @Inject(method = "addEntity(Lnet/minecraft/world/level/entity/EntityAccess;Z)Z", at = @At("RETURN"))
    private void fabrolia$onAddEntity(EntityAccess entityAccess, boolean newEntity, CallbackInfoReturnable<Boolean> cir) {
        if (Boolean.TRUE.equals(cir.getReturnValue()) && entityAccess instanceof ThrownEnderpearl pearl) {
            fabrolia$indexLoadedPearl(pearl);
        }
    }

    /** Visibility-start feed for {@link SpawnIndex}, {@link RestingEntities}, and {@link IslandFunctionHead}. Not
     *  addEntity: vanilla's spawn cap counts no entities of loaded but HIDDEN chunks. */
    @Inject(method = "startTracking(Lnet/minecraft/world/level/entity/EntityAccess;)V", at = @At("HEAD"))
    private void fabrolia$onStartTracking(EntityAccess entityAccess, CallbackInfo ci) {
        ServerLevel level = this.fabrolia$spawnIndexLevel;
        if (level != null && entityAccess instanceof Entity entity) {
            SpawnIndex.onTrackingStart(level, entity);
            fabrolia$updateResting(level, entity);
            IslandFunctionHead.entityVisible(level, entity);
        }
    }

    @Unique
    private void fabrolia$updateResting(ServerLevel level, Entity entity) {
        RestingEntities.update(level, entity,
                !entity.isRemoved() && !entity.isAlwaysTicking()
                        && this.chunkVisibility.get(entity.chunkPosition().pack()) == Visibility.TRACKED);
    }

    @Override
    public void fabrolia$restingEntityMoved(Entity entity) {
        ServerLevel level = this.fabrolia$spawnIndexLevel;
        if (level != null) fabrolia$updateResting(level, entity);
    }

    @Inject(method = "startTicking(Lnet/minecraft/world/level/entity/EntityAccess;)V", at = @At("HEAD"))
    private void fabrolia$onStartTicking(EntityAccess entityAccess, CallbackInfo ci) {
        ServerLevel level = this.fabrolia$spawnIndexLevel;
        if (level != null && entityAccess instanceof Entity entity) {
            RestingEntities.update(level, entity, false);
        }
    }

    @Inject(method = "stopTicking(Lnet/minecraft/world/level/entity/EntityAccess;)V", at = @At("HEAD"))
    private void fabrolia$onStopTicking(EntityAccess entityAccess, CallbackInfo ci) {
        ServerLevel level = this.fabrolia$spawnIndexLevel;
        if (level != null && entityAccess instanceof Entity entity) fabrolia$updateResting(level, entity);
    }

    /** Visibility-end feed for {@link SpawnIndex} and {@link RestingEntities}. */
    @Inject(method = "stopTracking(Lnet/minecraft/world/level/entity/EntityAccess;)V", at = @At("HEAD"))
    private void fabrolia$onStopTracking(EntityAccess entityAccess, CallbackInfo ci) {
        // A departing entity can already name the destination; this event belongs to this manager's level.
        ServerLevel level = this.fabrolia$spawnIndexLevel;
        if (level != null && entityAccess instanceof Entity entity) {
            SpawnIndex.onTrackingEnd(level, entity);
            RestingEntities.update(level, entity, false);
        }
    }
}
