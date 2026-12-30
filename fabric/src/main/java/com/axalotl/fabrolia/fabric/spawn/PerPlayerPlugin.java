package com.axalotl.fabrolia.fabric.spawn;

import com.axalotl.fabrolia.fabric.compat.FabricMobCompiler;
import com.bawnorton.mixinsquared.api.MixinCanceller;
import net.fabricmc.loader.api.FabricLoader;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Don't resolve optional target classes at all when the addon isn't installed. */
public final class PerPlayerPlugin implements IMixinConfigPlugin, MixinCanceller {
    private static final boolean ENABLED = FabricLoader.getInstance().isModLoaded("perplayerspawns");
    private static final String UPSTREAM = "dev.lambdacraft.perplayerspawns.mixin.";
    private static final Map<String, String> REPLACED = Map.of(
            "net.minecraft.server.level.ServerChunkCache", UPSTREAM + "ServerChunkCacheMixin",
            "net.minecraft.world.level.NaturalSpawner$SpawnState", UPSTREAM + "NaturalSpawnerSpawnStateMixin");
    private static final Set<String> CANCELLED = ConcurrentHashMap.newKeySet();
    private static volatile boolean selected;

    public static void requireSelection() {
        if (ENABLED && !selected) {
            throw new IllegalStateException("Fabrolia's Per Player Spawns mixins were not selected");
        }
    }

    // These methods were abstract on the older Sponge Mixin shipped by Fabric Loader.
    @Override public void onLoad(String mixinPackage) {}
    @Override public String getRefMapperConfig() { return null; }
    @Override public boolean shouldApplyMixin(String target, String mixin) {
        // Targets a method Balm merges into Level.
        return !mixin.startsWith("com.axalotl.fabrolia.fabric.mixin.balm.")
                || FabricLoader.getInstance().isModLoaded("balm");
    }
    @Override public void acceptTargets(Set<String> mine, Set<String> others) {}

    @Override public List<String> getMixins() {
        var selectors = FabricMobCompiler.selectors();
        if (!ENABLED) return selectors;
        selected = true;
        var result = new java.util.ArrayList<>(selectors);
        result.addAll(List.of("perplayer.ChunkSourceMixin", "perplayer.LevelCapsMixin", "perplayer.SpawnStateMixin",
                "perplayer.LocalCapAccess", "perplayer.PlayerCoverageMixin", "perplayer.PlayerSectionMixin",
                "perplayer.SpawnAdmissionMixin", "perplayer.DistanceMapMixin", "perplayer.PlayerSetAccess"));
        return result;
    }

    @Override public boolean shouldCancel(List<String> targets, String mixin) {
        if (!ENABLED || !REPLACED.containsValue(mixin)) return false;
        requireSelection();
        // 3.2.2 binds only Main's state and would count accepted mobs twice.
        // Retain its category redirect and its simulation-distance accessor.
        if (targets.size() != 1 || !mixin.equals(REPLACED.get(targets.getFirst()))) {
            throw new IllegalStateException("Unexpected Per Player Spawns 3.2.2 mixin target: " + mixin + " -> " + targets);
        }
        CANCELLED.add(mixin);
        return true;
    }

    @Override
    public void preApply(String target, ClassNode node, String mixin, IMixinInfo info) {
        // MixinSquared's target extension runs before this callback. Refuse
        // a missing/renamed stock mixin or an inactive canceller, not two cap owners.
        String upstream = REPLACED.get(target);
        if (ENABLED && upstream != null && !CANCELLED.contains(upstream)) {
            throw new IllegalStateException("Expected to cancel Per Player Spawns 3.2.2 mixin " + upstream);
        }
    }

    @Override public void postApply(String target, ClassNode node, String mixin, IMixinInfo info) {
        FabricMobCompiler.apply(target, node, mixin);
    }
}
