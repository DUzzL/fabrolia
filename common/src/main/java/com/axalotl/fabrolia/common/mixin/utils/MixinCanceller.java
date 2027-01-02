package com.axalotl.fabrolia.common.mixin.utils;

import com.axalotl.fabrolia.common.compat.OtherModOptions;
import com.axalotl.fabrolia.common.config.OptimizationStatuses;
import com.axalotl.fabrolia.common.config.OptimizationStatuses.Feature;
import com.axalotl.fabrolia.common.utils.FabroliaLithiumTickerTransform;
import com.axalotl.fabrolia.common.utils.ProximityRosterTransform;

import java.util.List;
import java.util.Map;

public class MixinCanceller implements com.bawnorton.mixinsquared.api.MixinCanceller {
    private static final String FABROLIA_LITHIUM = "com.axalotl.fabrolia.common.mixin.lithium.";

    /**
     * Fabrolia's Lithium mixins that hook members a Lithium mixin adds, or take the place of a Lithium mixin, with
     * that mixin. They apply only while Lithium applies it: its optimisations can be switched off one by one.
     * The others of the package need no more than an installed Lithium: their targets are classes of
     * Lithium's own, or they check at run time what is there.
     */
    static final Map<String, String> LITHIUM_COMPANIONS = Map.ofEntries(
            Map.entry("FabroliaLithiumBrainMemoryCounterMixin", "ai.task.memory_changes.BrainMixin"),
            Map.entry("FabroliaLithiumBrainMemoryBumpMixin", "ai.task.memory_changes.BrainMixin"),
            Map.entry("FabroliaLithiumCrowdSectionMixin", "util.section_data_storage.LevelChunkSectionMixin"),
            Map.entry("FabroliaLithiumPoiStorageMixin", "ai.poi.SectionStorageMixin"),
            Map.entry("FabroliaLithiumPoiSectionSnapshotMixin", "ai.poi.PoiSectionMixin"),
            Map.entry("FabroliaLithiumPoiTakeAtMixin", "ai.poi.PoiManagerMixin"),
            Map.entry("FabroliaLithiumHopperSleepMixin", "block.hopper.HopperBlockEntityMixin"),
            Map.entry("FabroliaLithiumBlockTickingMixin",
                    "world.block_entity_ticking.world_border.DirectBlockEntityTickInvokerMixin"),
            Map.entry("FabroliaLithiumInBlockStateMixin",
                    "entity.collisions.unpushable_cramming.EntityMixin"),
            Map.entry("FabroliaLithiumLevelActorThreadMixin", "util.block_entity_retrieval.LevelMixin"),
            // The last three replace what they name (cancelled below) or work only with the replacement.
            Map.entry("FabroliaLithiumClassGroupFilterableListMixin",
                    "chunk.entity_class_groups.ClassInstanceMultiMapMixin"),
            Map.entry("FabroliaLithiumEntitySectionMixin", "util.entity_movement_tracking.EntitySectionMixin"),
            Map.entry("FabroliaLithiumEntityMovementTrackerMixin",
                    "util.entity_movement_tracking.EntitySectionMixin"));

    // Seeded from the loader's mod list (audit D-18): MixinSquared asks per target
    // class while transforming, so a Fabrolia compat mixin whose target loads before
    // any Lithium/C2ME/VMP mixin name was seen used to be dropped silently. The
    // name sightings below stay as a second source.
    private boolean LITHIUM = modLoaded("lithium");
    private boolean VMP = modLoaded("vmp");
    private boolean C2ME = modLoaded("c2me");

    /** Fabric Loader or NeoForge FML, by reflection: common code links against neither. */
    static boolean modLoaded(String modId) {
        try {
            Class<?> fabric = Class.forName("net.fabricmc.loader.api.FabricLoader");
            Object loader = fabric.getMethod("getInstance").invoke(null);
            return (boolean) fabric.getMethod("isModLoaded", String.class).invoke(loader, modId);
        } catch (ClassNotFoundException absent) {
            // not Fabric
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            return false;
        }
        try {
            Class<?> list = Class.forName("net.neoforged.fml.loading.LoadingModList");
            Object mods = list.getMethod("get").invoke(null);
            return mods != null && list.getMethod("getModFileById", String.class).invoke(mods, modId) != null;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError absent) {
            return false;
        }
    }

    @Override
    public boolean shouldCancel(List<String> targetClassNames, String mixinClassName) {
        boolean cancel = shouldCancelInternal(targetClassNames, mixinClassName);
        if (!cancel) {
            ProximityRosterTransform.observeTargets(targetClassNames, mixinClassName);
            FabroliaLithiumTickerTransform.observeTargets(targetClassNames, mixinClassName);
        }
        return cancel;
    }

    private boolean shouldCancelInternal(List<String> targetClassNames, String mixinClassName) {
        if (mixinClassName.contains("lithium") && !mixinClassName.contains("fabrolia")) {
            LITHIUM = true;
        }
        if (mixinClassName.contains("c2me") && !mixinClassName.contains("fabrolia")) {
            C2ME = true;
        }
        if (mixinClassName.contains("ishland.vmp") && !mixinClassName.contains("fabrolia")) {
            VMP = true;
        }
        // Replaced by FabroliaC2meServerLevelActorThreadMixin (single-method provider).
        if (mixinClassName.equals(
                "com.ishland.c2me.fixes.worldgen.threading_issues.mixin.threading.MixinServerWorld")) {
            return true;
        }
        // Target conflict with Fabrolia's BrainMixin (@WrapMethod startEachNonRunningBehavior)
        // and exposes an unguarded MaskedList from getRunningBehaviors.
        if (mixinClassName.startsWith("net.caffeinemc.mods.lithium.mixin.ai.task.launch.")) {
            return true;
        }
        // Overwrites ensureLoadedAndValid with unguarded LongOpenHashSet fields; cancelling
        // restores vanilla (guarded by PoiManagerMixin) without a monitor that can deadlock getChunk.
        if (mixinClassName.equals("net.caffeinemc.mods.lithium.mixin.ai.poi.fast_portals.PoiManagerMixin")) {
            return true;
        }
        switch (mixinClassName) {
            case "com.ishland.c2me.base.mixin.instrumentation.MixinServerChunkManager":
            case "com.ishland.c2me.fixes.general.threading_issues.mixin.asynccatchers.MixinThreadedAnvilChunkStorage":
            case "com.ishland.c2me.fixes.worldgen.threading_issues.mixin.threading_detections.random_instances.MixinWorld":

            // Superseded by AttributeMapMixin at the same <init> RETURN point (avoids order ambiguity).
            case "net.caffeinemc.mods.lithium.mixin.collections.attributes.AttributeMapMixin":

            // Replaced by FabroliaLithiumEntitySectionMixin (sole lock-free implementor of movement-tracker
            // interfaces).
            case "net.caffeinemc.mods.lithium.mixin.util.entity_movement_tracking.EntitySectionMixin":

            // Fabrolia installs the concurrent type index at constructor return.
            case "net.caffeinemc.mods.lithium.mixin.collections.entity_by_type.ClassInstanceMultiMapMixin":
            case "net.caffeinemc.mods.lithium.mixin.collections.entity_filtering.ClassInstanceMultiMapMixin":
            case "com.ishland.vmp.mixins.general.collections.MixinTypeFilterableList":

            // Replaced by FabroliaLithiumClassGroupFilterableListMixin (ordered snapshots of mutations).
            case "net.caffeinemc.mods.lithium.mixin.chunk.entity_class_groups.ClassInstanceMultiMapMixin":

            case "me.drex.vanish.mixin.interaction.SimpleCriterionTriggerMixin":
                return true;
        }
        if (mixinClassName.startsWith(FABROLIA_LITHIUM)) {
            String provider = LITHIUM_COMPANIONS.get(mixinClassName.substring(FABROLIA_LITHIUM.length()));
            if (!LITHIUM) return true;
            if (provider == null || OtherModOptions.lithiumApplies(provider)) return false;
            OptimizationStatuses.mixinUnavailable(Feature.LITHIUM,
                    "Lithium (lithium) does not apply " + provider);
            return true;
        }
        // C2ME-paired mixins (chunk system, POI unload/residency, actor-thread check, worker cache unit).
        if (mixinClassName.endsWith("com.axalotl.fabrolia.common.mixin.c2me.TheChunkSystemMixin") ||
                mixinClassName.endsWith("com.axalotl.fabrolia.common.mixin.c2me.PoiUnloadGuardMixin") ||
                mixinClassName.endsWith("com.axalotl.fabrolia.common.mixin.c2me.FabroliaC2mePoiResidencyMixin") ||
                mixinClassName.endsWith("com.axalotl.fabrolia.common.mixin.c2me.FabroliaC2meChunkTeardownMixin") ||
                mixinClassName.endsWith("com.axalotl.fabrolia.common.mixin.c2me.FabroliaC2meTeardownCancellationMixin") ||
                mixinClassName.endsWith("com.axalotl.fabrolia.common.mixin.c2me.FabroliaC2meLevelThreadAccessor") ||
                mixinClassName.endsWith("com.axalotl.fabrolia.common.mixin.c2me.FabroliaC2meServerLevelActorThreadMixin") ||
                mixinClassName.endsWith("com.axalotl.fabrolia.common.mixin.c2me.FabroliaC2meWorkerChunkCacheMixin") ||
                mixinClassName.endsWith("com.axalotl.fabrolia.common.mixin.c2me.FabroliaC2meHolderStatusTransitionMixin") ||
                mixinClassName.endsWith("com.axalotl.fabrolia.common.mixin.c2me.FabroliaC2meDeferredStatusTransitionMixin")) {
            return !C2ME;
        }
        // Gate VMP mixins (including @Pseudo ones so required injectors bind loudly when VMP is present).
        if (mixinClassName.endsWith("com.axalotl.fabrolia.common.mixin.vmp."
                + "FabroliaVmpAreaMapAccessor")
                || mixinClassName.endsWith("com.axalotl.fabrolia.common.mixin.vmp."
                + "FabroliaVmpAreaPlayerChunkWatchingManagerMixin")
                || mixinClassName.endsWith("com.axalotl.fabrolia.common.mixin.vmp."
                + "FabroliaVmpSpawnCandidateMixin")) {
            return !VMP;
        }
        // Hooks vmp$tickAlways, which VMP adds only with use_optimized_entity_tracking.
        if (mixinClassName.endsWith("com.axalotl.fabrolia.common.mixin.vmp."
                + "FabroliaVmpPairingRefreshMixin")) {
            if (!VMP) return true;
            if (OtherModOptions.vmpApplies(
                    "playerwatching.optimize_nearby_entity_tracking_lookups.MixinEntityTrackerEntry")) return false;
            OptimizationStatuses.mixinUnavailable(Feature.VMP_PAIRING,
                    "Very Many Players (vmp) disabled optimized nearby tracking");
            return true;
        }
        return mixinClassName.endsWith("com.cupboard.mixin.ServerAddEntityMixin");
    }
}
