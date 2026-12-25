package com.axalotl.fabrolia.common.parallelised.utils;

import java.util.List;

/** No Minecraft types here: MixinSquared calls this before the target classes can be loaded. */
public final class PathSearchCompatibility {
    private static volatile boolean nativeDistance = true;
    private static volatile boolean nativeWalk = true;
    private static volatile boolean nativePoiOrder = true;
    private static volatile boolean nativeSectionReads = true;
    private static volatile boolean nativeGates = true;
    private static volatile boolean nativeClassification = true;
    private static volatile boolean nativeContainerWrites = true;

    private PathSearchCompatibility() {}

    public static void observeTargets(List<String> targets, String mixin) {
        if (mixin.startsWith("com.axalotl.fabrolia.common.mixin.")) return;
        if (!mixin.equals("com.ishland.c2me.base.mixin.access.IWeightedList")) {
            for (String target : targets) {
                if (target.startsWith("net.minecraft.world.entity.ai.behavior.GateBehavior")
                        || target.equals("net.minecraft.world.entity.ai.behavior.ShufflingList")) {
                    nativeGates = false;
                }
            }
        }
        // ServerCore changes only the target map construction, not the distance function.
        if (targets.contains("net.minecraft.world.level.pathfinder.Node")
                || targets.contains("net.minecraft.world.level.pathfinder.Target")
                || (targets.contains("net.minecraft.world.level.pathfinder.PathFinder")
                    && !mixin.equals("me.wesley1808.servercore.mixin.optimizations.misc.PathFinderMixin"))) {
            nativeDistance = false;
        }
        // Passable Foliage's two hooks classify leaves in the live evaluator/context, including
        // the mob's Leaf Walker state. We still ask that evaluator for every certified step.
        if (targets.contains("net.minecraft.world.level.pathfinder.NodeEvaluator")
                || targets.contains("net.minecraft.world.level.pathfinder.BinaryHeap")
                || targets.contains("net.minecraft.world.level.pathfinder.PathType")
                || (targets.contains("net.minecraft.world.level.pathfinder.WalkNodeEvaluator")
                    && !mixin.equals("net.caffeinemc.mods.lithium.mixin.ai.pathing.WalkNodeEvaluatorMixin")
                    && !mixin.equals("net.fabricmc.fabric.mixin.content.registry.WalkNodeEvaluatorMixin")
                    && !mixin.equals("snownee.passablefoliage.mixin.fabric.WalkNodeEvaluatorMixin"))
                || (targets.contains("net.minecraft.world.level.pathfinder.PathfindingContext")
                    && !mixin.equals("net.caffeinemc.mods.lithium.mixin.ai.pathing.PathfindingContextMixin")
                    && !mixin.equals("net.caffeinemc.mods.lithium.mixin.ai.pathing.PathfindingContextAccessor")
                    && !mixin.equals("net.fabricmc.fabric.mixin.content.registry.PathfindingContextMixin")
                    && !mixin.equals("snownee.passablefoliage.mixin.PathfindingContextMixin"))) {
            disableWalkShortcuts();
        }
        if (targets.contains("net.minecraft.world.level.chunk.storage.SectionStorage")) {
            nativeSectionReads = false;
        }
        observeClassification(targets, mixin);
        // Wover repairs old bed entries in checkConsistencyWithBlocks. Any other
        // transformer might replace the comparator or wrap Stream.sorted itself.
        if (targets.contains("net.minecraft.world.entity.ai.village.poi.PoiManager")
                && !mixin.equals("org.betterx.wover.poi.mixin.PoiManagerMixin")) {
            nativePoiOrder = false;
        }
    }

    // These only answer from block states (Fabric's providers and Passable Foliage's Leaf Walker are
    // asked at run time); any other hook may answer from the mob or the position.
    private static void observeClassification(List<String> targets, String mixin) {
        if ((targets.contains("net.minecraft.world.level.pathfinder.WalkNodeEvaluator")
                || targets.contains("net.minecraft.world.level.pathfinder.PathfindingContext")
                || targets.contains("net.minecraft.world.level.pathfinder.PathTypeCache"))
                && !mixin.equals("net.fabricmc.fabric.mixin.content.registry.WalkNodeEvaluatorMixin")
                && !mixin.equals("net.fabricmc.fabric.mixin.content.registry.PathfindingContextMixin")
                && !mixin.equals("snownee.passablefoliage.mixin.fabric.WalkNodeEvaluatorMixin")
                && !mixin.equals("snownee.passablefoliage.mixin.PathfindingContextMixin")) {
            nativeClassification = false;
        }
        // None of these container mixins adds a way to change the contents.
        if (targets.contains("net.minecraft.world.level.chunk.PalettedContainer")
                && !mixin.equals("org.embeddedt.modernfix.common.mixin.perf.compact_bit_storage.PalettedContainerMixin")
                && !mixin.equals("malte0811.ferritecore.mixin.threaddetec.PalettedContainerMixin")
                && !mixin.equals("net.caffeinemc.mods.sodium.mixin.core.world.chunk.PalettedContainerMixin")) {
            nativeContainerWrites = false;
        }
    }

    public static boolean nativeClassification() {
        return nativeClassification;
    }

    public static boolean nativeContainerWrites() {
        return nativeContainerWrites;
    }

    public static void disableWalkShortcuts() {
        nativeWalk = false;
    }

    public static boolean nativeWalk() {
        return nativeWalk && nativeDistance;
    }

    public static boolean nativeGates() {
        return nativeGates;
    }

    public static boolean nativePoiColumns() {
        return nativePoiOrder && nativeSectionReads;
    }

    public static boolean nativePoiOrder() {
        return nativePoiOrder;
    }

    static boolean nativeDistance() {
        return nativeDistance;
    }
}
