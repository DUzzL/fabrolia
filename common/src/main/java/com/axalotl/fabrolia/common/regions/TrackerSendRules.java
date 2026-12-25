package com.axalotl.fabrolia.common.regions;

import java.util.List;
import java.util.Set;

/**
 * Whether {@code ServerEntity.sendChanges} is still the body which may run on a
 * shared-flush helper. No Minecraft types here: MixinSquared calls this before the
 * target classes can be loaded.
 */
public final class TrackerSendRules {
    private static final Set<String> TARGETS = Set.of(
            "net.minecraft.server.level.ServerEntity",
            "net.minecraft.server.level.ChunkMap$TrackedEntity",
            "net.minecraft.network.syncher.SynchedEntityData",
            "net.minecraft.world.entity.ai.attributes.AttributeMap");
    // None of these adds to sendChanges or to the tracker's send methods: they hook
    // pairing, allocate the viewer set or only expose members.
    private static final Set<String> UNRELATED = Set.of(
            "net.fabricmc.fabric.mixin.networking.ServerEntityMixin",
            "net.fabricmc.fabric.mixin.networking.accessor.EntityTrackerAccessor",
            "me.steinborn.krypton.mixin.shared.network.microopt.ServerEntityMixin",
            "net.caffeinemc.mods.lithium.mixin.alloc.entity_tracker.ChunkMap$TrackedEntityMixin",
            "com.ishland.vmp.mixins.access.IEntityTrackerEntry",
            "com.ishland.vmp.mixins.access.IThreadedAnvilChunkStorageEntityTracker",
            "com.ishland.vmp.mixins.entitytracker.MixinThreadedAnvilChunkStorage",
            "com.ishland.vmp.mixins.entitytracker.MixinThreadedAnvilChunkStorageEntityTracker",
            "com.ishland.vmp.mixins.playerwatching.optimize_nearby_entity_tracking_lookups.MixinEntityTrackerEntry",
            "com.ishland.vmp.mixins.playerwatching.optimize_nearby_entity_tracking_lookups.MixinThreadedAnvilChunkStorage",
            "com.ishland.vmp.mixins.playerwatching.optimize_nearby_entity_tracking_lookups.MixinThreadedAnvilChunkStorageEntityTracker");

    private static volatile boolean nativeSends = true;

    private TrackerSendRules() {}

    public static void observeTargets(List<String> targets, String mixin) {
        if (mixin.startsWith("com.axalotl.fabrolia.") || UNRELATED.contains(mixin)) return;
        for (String target : targets) {
            if (TARGETS.contains(target.replace('/', '.'))) nativeSends = false;
        }
    }

    static boolean nativeSends() {
        return nativeSends;
    }
}
