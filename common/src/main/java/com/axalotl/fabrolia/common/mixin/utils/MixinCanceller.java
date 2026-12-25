package com.axalotl.fabrolia.common.mixin.utils;

import com.axalotl.fabrolia.common.parallelised.utils.PathSearchCompatibility;
import com.axalotl.fabrolia.common.regions.TrackerSendRules;
import com.axalotl.fabrolia.common.regions.crowd.CrowdGameEventLevel;
import com.axalotl.fabrolia.common.regions.crowd.CrowdPhase;
import com.axalotl.fabrolia.common.regions.crowd.CrowdSectionMoves;
import com.axalotl.fabrolia.common.utils.BrainCompatibility;
import com.axalotl.fabrolia.common.utils.ProximityRosterTransform;
import com.axalotl.fabrolia.common.utils.SelectorAbsence;

import java.util.List;

public class MixinCanceller implements com.bawnorton.mixinsquared.api.MixinCanceller {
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
            SelectorAbsence.Hooks.observeTargets(targetClassNames, mixinClassName);
            PathSearchCompatibility.observeTargets(targetClassNames, mixinClassName);
            BrainCompatibility.observeTargets(targetClassNames, mixinClassName);
            CrowdGameEventLevel.ListenerSections.observeTargets(targetClassNames, mixinClassName);
            CrowdPhase.PairRules.observeTargets(targetClassNames, mixinClassName);
            CrowdSectionMoves.Hooks.observeTargets(targetClassNames, mixinClassName);
            TrackerSendRules.observeTargets(targetClassNames, mixinClassName);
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
        // C2ME 0.4.2-alpha.0.41: this class contains no state and exactly one
        // injection handler.  Its @WrapOperation makes ServerLevel#getNextEntityId
        // call hasEntityWithId only when IWorld#getThread equals currentThread.
        // Cancel the one-method provider; the paired Fabrolia wrapper
        // (FabroliaC2meServerLevelActorThreadMixin) reproduces its complete
        // semantics. Do not broaden this to the package or module.
        if (mixinClassName.equals(
                "com.ishland.c2me.fixes.worldgen.threading_issues.mixin.threading.MixinServerWorld")) {
            return true;
        }
        // Do not install competing gate overwrites or a second small-box traversal.
        if (LITHIUM && (mixinClassName.equals("com.axalotl.fabrolia.common.mixin.entity.behavior.GateBehaviorMixin")
                || mixinClassName.equals("com.axalotl.fabrolia.common.mixin.entity.behavior.ShufflingListEntriesAccessor")
                || mixinClassName.equals("com.axalotl.fabrolia.common.mixin.entity.movement.NarrowSectionQueryMixin")
                || mixinClassName.equals("com.axalotl.fabrolia.common.mixin.entity.movement.EntityGetterColliderSelectorMixin")
                || mixinClassName.equals("com.axalotl.fabrolia.common.mixin.entity.movement.LevelColliderWalkMixin"))) {
            return true;
        }
        // ai.task.launch — a genuine target conflict, NOT a crutch.
        //
        // lithium's launch/BrainMixin @Overwrite's Brain.startEachNonRunningBehavior
        // (cached possibleTasks list) and Brain.getRunningBehaviors (a MaskedList),
        // and maintains that MaskedList from four more injectors. Fabrolia's own
        // entity/BrainMixin (priority 1500) already @WrapMethod's
        // startEachNonRunningBehavior with a volatile flat (activity, behaviors[])
        // snapshot and never calls original — so lithium's @Overwrite of that method
        // is dead code, while its runningTasks bookkeeping keeps running against a
        // list nothing rebuilds. Two implementations of the same method, ours wins,
        // theirs is left half-live. On top of that lithium's MaskedList has no
        // Fabrolia guard: ReferenceMaskedListMixin below targets a DIFFERENT class
        // (common.util.collections.ReferenceMaskedList, used by the cramming
        // EntitySection path), not the plain MaskedList that launch hands out of
        // getRunningBehaviors. If launch is ever wanted, clone ReferenceMaskedListMixin
        // against MaskedList first and drop Fabrolia's startEachNonRunningBehavior wrap.
        //
        // The rest of ai.task is ENABLED as of 2026-08-01. It used to be cancelled
        // wholesale to kill the villager freeze (2026-07-14 bisect: fabrolia+lithium =
        // stationary villagers). The recorded diagnosis on that cancel — "a memory-change
        // counter with no cross-thread visibility" — was WRONG, and the fix is now in
        // mixin/lithium/FabroliaLithiumBrainMemoryCounterMixin (atomic, fenced counter)
        // + FabroliaLithiumBrainMemoryBumpMixin (a bump AFTER every mutation). The real
        // defect was ORDERING, not visibility: ai.task.memory_changes bumps the counter
        // BEFORE the mutation it announces, so a reader in that window caches a result
        // computed from pre-mutation state against the post-bump count and the start gate
        // latches FOREVER. See those two classes for the full writeup. ai.task.replace_streams
        // and ai.task.run are stateless and were never implicated.
        if (mixinClassName.startsWith("net.caffeinemc.mods.lithium.mixin.ai.task.launch.")) {
            return true;
        }
        // Task #38 (review D5): fast_portals @Overwrite's ensureLoadedAndValid
        // with two unguarded @Unique fields on PoiManager (preloadedCenterChunks:
        // plain LongOpenHashSet, clear()+add on every call; preloadRadius) that
        // region workers hit concurrently via AcquirePoi-class behaviors — the
        // same fastutil-rehash AIOOBE family as the 2026-07-29 01:51 crash, live.
        // Do NOT monitor-wrap it instead: the body calls getChunk(EMPTY), and a
        // main caller waiting on that monitor while a worker-holder waits on the
        // chunk future is precisely the task-#32 nav-monitor deadlock shape.
        // Cancelling restores the vanilla body, whose loadedChunks dedup set is
        // replaced with a concurrent one in PoiManagerMixin. The package's
        // PortalForcerMixin stays active — it only needs ensureLoadedAndValid
        // (vanilla now) and lithium$findNearestForPortalLogic (ai.poi, alive).
        if (mixinClassName.equals("net.caffeinemc.mods.lithium.mixin.ai.poi.fast_portals.PoiManagerMixin")) {
            return true;
        }
        switch (mixinClassName) {
            case "com.ishland.c2me.base.mixin.instrumentation.MixinServerChunkManager":
            case "com.ishland.c2me.fixes.general.threading_issues.mixin.asynccatchers.MixinThreadedAnvilChunkStorage":
            case "com.ishland.c2me.fixes.worldgen.threading_issues.mixin.threading_detections.random_instances.MixinWorld":

            // SUPERSEDED, not disabled. lithium re-seats AttributeMap's
            // attributesToUpdate/attributesToSync from @Inject(<init>, RETURN) purely to
            // get ReferenceOpenHashSets with initial capacity 0; vanilla 26.2 already uses
            // ObjectOpenHashSet and AttributeInstance overrides neither equals nor hashCode,
            // so the two are semantically identical and NEITHER is thread-safe. Fabrolia's
            // entity/AttributeMapMixin (priority 1500) installs ConcurrentCollections.newHashSet()
            // at the same injection point. Keeping both would make the winner depend on
            // callback ordering at an identical injection point; the win forgone is two
            // allocations. If both are ever wanted, the robust lever is order = MAX_VALUE
            // on Fabrolia's @Inject, not mixin priority.
            case "net.caffeinemc.mods.lithium.mixin.collections.attributes.AttributeMapMixin":

            // MATCHED PAIR with mixin/lithium/FabroliaLithiumEntitySectionMixin — the cancel
            // exists so that Fabrolia's class is the SOLE implementor of lithium's
            // EntityMovementTrackerSection / PositionedEntityTrackingSection duck interfaces
            // on EntitySection. lithium's version adds three plain mutable fields (a
            // ReferenceOpenHashSet of visibility listeners, an ArrayList[] of per-class
            // once-listeners, a long[] of change times) and mutates them from every worker
            // that moves an entity. Fabrolia's is a full lock-free reimplementation of the
            // same interfaces (ConcurrentHashMap key set, CAS-installed
            // AtomicReferenceArray<ConcurrentLinkedQueue>, AtomicLongArray). DO NOT un-cancel:
            // two implementations of the same interface methods on one class is a mixin apply
            // error at best and silent duplicate state at worst.
            case "net.caffeinemc.mods.lithium.mixin.util.entity_movement_tracking.EntitySectionMixin":

            // Fabrolia's iterator() already walks allInstances directly. With this redirect in
            // EntitySection.getEntities, CrowdSpatialTransform cannot verify the query.
            case "net.caffeinemc.mods.lithium.mixin.alloc.entity_iteration.EntitySectionMixin":

            // Fabrolia installs the concurrent type index at constructor return.
            // Lithium's earlier byClass copy would be allocated and discarded.
            case "net.caffeinemc.mods.lithium.mixin.collections.entity_by_type.ClassInstanceMultiMapMixin":
            case "net.caffeinemc.mods.lithium.mixin.collections.entity_filtering.ClassInstanceMultiMapMixin":
            case "com.ishland.vmp.mixins.general.collections.MixinTypeFilterableList":

            // Separate from find: this provider implements ClassGroupFilterableList and
            // mutates its group cache at add/remove HEAD. FabroliaLithiumClassGroupFilterableListMixin
            // supplies that interface with ordered snapshots of successful mutations instead.
            case "net.caffeinemc.mods.lithium.mixin.chunk.entity_class_groups.ClassInstanceMultiMapMixin":

            case "me.drex.vanish.mixin.interaction.SimpleCriterionTriggerMixin":
                return true;
        }
        // Fabrolia mixins that reference lithium types or lithium-merged members
        // directly: they must not even load without lithium present.
        if (mixinClassName.endsWith("com.axalotl.fabrolia.common.mixin.lithium.LithiumServerLevel") ||
                mixinClassName.endsWith("com.axalotl.fabrolia.common.mixin.lithium.LithiumGameEventDispatcherStorage") ||
                mixinClassName.endsWith("com.axalotl.fabrolia.common.mixin.lithium.ReferenceMaskedListMixin") ||
                mixinClassName.endsWith("com.axalotl.fabrolia.common.mixin.lithium.FabroliaLithiumEntitySectionMixin") ||
                mixinClassName.endsWith("com.axalotl.fabrolia.common.mixin.lithium.FabroliaLithiumEntityMovementTrackerMixin") ||
                mixinClassName.endsWith("com.axalotl.fabrolia.common.mixin.lithium.FabroliaLithiumInternerMixin") ||
                // Task #41: cast to Lithium's MemoryModificationCounter / target
                // Lithium's own mixin class, so neither may load without Lithium.
                mixinClassName.endsWith("com.axalotl.fabrolia.common.mixin.lithium.FabroliaLithiumBrainMemoryCounterMixin") ||
                mixinClassName.endsWith("com.axalotl.fabrolia.common.mixin.lithium.FabroliaLithiumBrainMemoryBumpMixin") ||
                mixinClassName.endsWith("com.axalotl.fabrolia.common.mixin.lithium.FabroliaLithiumClassGroupFilterableListMixin") ||
                // A5 owner-turn compatibility: wraps a method Lithium merges
                // onto Level, so it may not load without Lithium.
                mixinClassName.endsWith("com.axalotl.fabrolia.common.mixin.lithium.FabroliaLithiumLevelActorThreadMixin") ||
                // These hooks require Lithium-merged members, including the hopper search stamps.
                mixinClassName.endsWith("com.axalotl.fabrolia.common.mixin.lithium.FabroliaLithiumHopperSleepMixin") ||
                mixinClassName.endsWith("com.axalotl.fabrolia.common.mixin.lithium.FabroliaLithiumInBlockStateMixin") ||
                mixinClassName.endsWith("com.axalotl.fabrolia.common.mixin.lithium.FabroliaLithiumPoiStorageMixin") ||
                mixinClassName.endsWith("com.axalotl.fabrolia.common.mixin.lithium.FabroliaLithiumPoiSectionSnapshotMixin") ||
                mixinClassName.endsWith("com.axalotl.fabrolia.common.mixin.lithium.FabroliaLithiumPoiTakeAtMixin") ||
                mixinClassName.endsWith("com.axalotl.fabrolia.common.mixin.lithium.FabroliaLithiumPushQueryMixin")) {
            return !LITHIUM;
        }
        if (mixinClassName.endsWith("com.axalotl.fabrolia.common.mixin.c2me.TheChunkSystemMixin") ||
                // Task #38 (review D3): wraps the C2ME-merged c2me$unloadPoi.
                mixinClassName.endsWith("com.axalotl.fabrolia.common.mixin.c2me.PoiUnloadGuardMixin") ||
                mixinClassName.endsWith("com.axalotl.fabrolia.common.mixin.c2me.FabroliaC2mePoiResidencyMixin") ||
                // Replacement of C2ME's entity-id thread check. The accessor/wrapper
                // form a pair and must both disappear when C2ME is not present.
                mixinClassName.endsWith("com.axalotl.fabrolia.common.mixin.c2me.FabroliaC2meLevelThreadAccessor") ||
                mixinClassName.endsWith("com.axalotl.fabrolia.common.mixin.c2me.FabroliaC2meServerLevelActorThreadMixin") ||
                // Worker FULL-chunk cache: the lookup, its C2ME-shortcut
                // capture and the two holder-transition brackets it is exact
                // against form one unit and must all disappear without C2ME.
                mixinClassName.endsWith("com.axalotl.fabrolia.common.mixin.c2me.FabroliaC2meWorkerChunkCacheMixin") ||
                mixinClassName.endsWith("com.axalotl.fabrolia.common.mixin.c2me.FabroliaC2meHolderStatusTransitionMixin") ||
                mixinClassName.endsWith("com.axalotl.fabrolia.common.mixin.c2me.FabroliaC2meDeferredStatusTransitionMixin")) {
            return !C2ME;
        }
        // Exact VMP 0.2.0+beta.7.236 player-watching hardening and the
        // VMP-merged vmp$tickAlways target. Gate the @Pseudo ones as well: with
        // VMP absent there is no target; with VMP present every required
        // injector must bind or fail loudly.
        if (mixinClassName.endsWith("com.axalotl.fabrolia.common.mixin.vmp."
                + "FabroliaVmpAreaMapAccessor")
                || mixinClassName.endsWith("com.axalotl.fabrolia.common.mixin.vmp."
                + "FabroliaVmpAreaPlayerChunkWatchingManagerMixin")
                || mixinClassName.endsWith("com.axalotl.fabrolia.common.mixin.vmp."
                + "FabroliaVmpSpawnCandidateMixin")
                || mixinClassName.endsWith("com.axalotl.fabrolia.common.mixin.vmp."
                + "FabroliaVmpPairingRefreshMixin")) {
            return !VMP;
        }
        return mixinClassName.endsWith("com.cupboard.mixin.ServerAddEntityMixin");
    }
}
