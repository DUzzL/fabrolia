package com.axalotl.fabrolia.common.mixin.lithium;

import com.axalotl.fabrolia.common.parallelised.utils.FabroliaNavAudit;
import com.axalotl.fabrolia.common.parallelised.utils.FabroliaNavigationBatch;
import com.axalotl.fabrolia.common.parallelised.utils.FabroliaPushableEntityQuery;
import com.axalotl.fabrolia.common.parallelised.utils.FabroliaSafeNavigation;
import com.axalotl.fabrolia.common.parallelised.utils.NavAuditSupport;
import com.axalotl.fabrolia.common.parallelised.utils.NavigationBatchState;
import com.axalotl.fabrolia.common.regions.CrowdRandom;
import com.axalotl.fabrolia.common.regions.MobTurn;
import com.axalotl.fabrolia.common.regions.NavRecompute;
import com.llamalad7.mixinextras.sugar.Local;
import net.caffeinemc.mods.lithium.common.entity.NavigatingEntity;
import net.caffeinemc.mods.lithium.common.entity.pushable.PushableEntityClassGroup;
import net.caffeinemc.mods.lithium.common.world.ServerWorldExtended;
import net.caffeinemc.mods.lithium.common.world.WorldHelper;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.WritableLevelData;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

@Mixin(value = ServerLevel.class, priority = 1500)
public abstract class LithiumServerLevel extends Level implements WorldGenLevel, ServerWorldExtended,
        FabroliaPushableEntityQuery, FabroliaNavigationBatch, FabroliaNavAudit {

    @Unique
    private final NavigationBatchState<PathNavigation> fabrolia$navigationState = new NavigationBatchState<>();

    protected LithiumServerLevel(WritableLevelData levelData, ResourceKey<Level> dimension, RegistryAccess registryAccess, Holder<DimensionType> dimensionTypeRegistration, boolean isClientSide, int maxChainedNeighborUpdates) {
        super(levelData, dimension, registryAccess, dimensionTypeRegistration, isClientSide, maxChainedNeighborUpdates);
    }

    /**
     * Queries Fabrolia's copy-on-write MAYBE_PUSHABLE class-group snapshot (preserving insertion
     * order and the caller's selector) instead of snapshotting the full ClassInstanceMultiMap.
     */
    @Override
    public List<Entity> fabrolia$getPushableEntitiesOrNull(
            Entity pusher, AABB boundingBox, Predicate<? super Entity> selector) {
        if (WorldHelper.CUSTOM_TYPE_FILTERABLE_LIST_DISABLED) {
            return null; // Lithium's option chunk.entity_class_groups is off: there is no class-group index
        }
        var cache = WorldHelper.getEntityCacheOrNull(this);
        if (cache == null) {
            return null;
        }
        return WorldHelper.getEntitiesOfEntityGroupWithoutDragonPieces(
                cache, pusher, PushableEntityClassGroup.MAYBE_PUSHABLE,
                boundingBox, selector);
    }

    @Inject(
            method = "sendBlockUpdated",
            at = @At(
                    value = "INVOKE",
                    target = "Ljava/util/Set;iterator()Ljava/util/Iterator;"
            )
    )
    private void updateActiveListeners(BlockPos pos, BlockState oldState, BlockState newState, int arg3, CallbackInfo ci, @Local(ordinal = 0) List<PathNavigation> list) {
        List<PathNavigation> navs = fabrolia$navigationState.activeSnapshot();
        for (int i = 0, n = navs.size(); i < n; i++) {
            PathNavigation nav = navs.get(i);
            Mob mob = ((FabroliaSafeNavigation) nav).fabrolia$navMob();
            if (mob == null || mob.isRemoved()) continue;
            if (((FabroliaSafeNavigation) nav).fabrolia$shouldRecomputePathSafe(pos)
                    && !fabrolia$navigationState.defer(nav)) {
                // A batch may have closed while the safe predicate ran; falls through to owner-routed list.
                list.add(nav);
            }
        }
    }

    @Override
    public void lithium$setNavigationActive(Mob mobEntity) {
        PathNavigation nav = ((NavigatingEntity) mobEntity).lithium$getRegisteredNavigation();
        if (nav == null) return;
        if (CrowdRandom.ENABLED && MobTurn.active()) MobTurn.record(() -> fabrolia$navigationState.activate(nav));
        else fabrolia$navigationState.activate(nav);
    }

    @Override
    public void lithium$setNavigationInactive(Mob mobEntity) {
        PathNavigation nav = ((NavigatingEntity) mobEntity).lithium$getRegisteredNavigation();
        if (nav == null) return;
        if (CrowdRandom.ENABLED && MobTurn.active()) MobTurn.record(() -> fabrolia$navigationState.deactivate(nav));
        else fabrolia$navigationState.deactivate(nav);
    }

    /**
     * Periodically drops leaked active navigations whose mob was unloaded/removed without
     * hitting the stop-navigation seam (called every 256 gt).
     */
    @Override
    public void fabrolia$sweepNavLeaks() {
        List<PathNavigation> leaks = new ArrayList<>();
        ServerLevel self = (ServerLevel) (Object) this;
        for (PathNavigation nav : fabrolia$navigationState.activeSnapshot()) {
            Mob mob = ((FabroliaSafeNavigation) nav).fabrolia$navMob();
            if (NavAuditSupport.gone(self, mob)) {
                leaks.add(nav);
            }
        }
        // Entity-section lookup above must never run under the publication lock.
        if (!leaks.isEmpty()) fabrolia$navigationState.deactivateAll(List.copyOf(leaks));
    }

    @Override
    public void fabrolia$beginNavigationBatch() {
        fabrolia$navigationState.beginBatch();
    }

    @Override
    public void fabrolia$endNavigationBatch() {
        fabrolia$navigationState.endBatch();
    }

    /** Routes batched recomputes through each nav's owning island to avoid cross-thread monitor entry. */
    @Override
    public void fabrolia$drainNavigationBatch() {
        for (PathNavigation nav : fabrolia$navigationState.detachReady()) {
            NavRecompute.recomputeOwnerSafe((ServerLevel) (Object) this, nav);
        }
    }
}