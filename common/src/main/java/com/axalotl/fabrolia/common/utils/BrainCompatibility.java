package com.axalotl.fabrolia.common.utils;

import java.util.List;

/**
 * Which brain shortcuts another mod's mixins rule out. No Minecraft types here: MixinSquared calls
 * this before the target classes can be loaded.
 */
public final class BrainCompatibility {
    private static final String AI = "net.minecraft.world.entity.ai.";
    /** NeoForge reads villager hostiles from a data map, so vanilla's immutable table is not the answer there. */
    private static final boolean VANILLA_HOSTILE_TABLE =
            !present("net.neoforged.neoforge.registries.datamaps.builtin.NeoForgeDataMaps");

    private static volatile boolean declarative = true;
    private static volatile boolean brainReads = true;
    private static volatile boolean behaviorEntry = true;
    private static volatile boolean poiCallers = true;
    private static volatile boolean poiSections = true;
    private static volatile boolean secondaryPoi = true;
    private static volatile boolean hostileScan = true;

    private BrainCompatibility() {}

    public static void observeTargets(List<String> targets, String mixin) {
        if (mixin.startsWith("com.axalotl.fabrolia.common.mixin.")) return;
        // Lithium's Brain mixins count and store memories; none changes what a read answers.
        boolean lithium = mixin.startsWith("net.caffeinemc.mods.lithium.");
        // Friends&Foes adds its own entity types to both answers, still by entity type alone,
        // and lists no villager.
        boolean typeOnlyHostiles = mixin.equals("com.faboslav.friendsandfoes.common.mixin.VillagerHostilesSensorMixin");
        for (String target : targets) {
            if (!target.startsWith("net.minecraft.world.")) continue;
            if ((target.equals(AI + "Brain") || target.equals(AI + "memory.MemorySlot")) && !lithium) {
                brainReads = false;
                declarative = false;
            }
            if (target.startsWith(AI + "behavior.declarative.") || target.equals(AI + "behavior.OneShot")) {
                declarative = false;
            }
            if (target.equals(AI + "behavior.Behavior")) behaviorEntry = false;
            if (target.equals(AI + "behavior.AcquirePoi") || target.equals(AI + "behavior.SetClosestHomeAsWalkTarget")
                    || target.equals(AI + "sensing.NearestBedSensor")) {
                poiCallers = false;
            }
            if (target.equals(AI + "village.poi.PoiSection")) poiSections = false;
            if (target.equals(AI + "sensing.SecondaryPoiSensor")) secondaryPoi = false;
            if ((target.equals(AI + "sensing.VillagerHostilesSensor") && !typeOnlyHostiles)
                    || target.equals(AI + "sensing.NearestVisibleLivingEntitySensor")
                    || target.equals(AI + "memory.NearestVisibleLivingEntities")) {
                hostileScan = false;
            }
        }
    }

    /** A one-shot's memory conditions may be checked without running its trigger. */
    public static boolean nativeDeclarative() {
        return declarative;
    }

    /** Memory slots and the sensor map are what vanilla's accessors would answer. */
    public static boolean nativeBrainReads() {
        return brainReads;
    }

    public static boolean nativeBehaviorEntry() {
        return behaviorEntry;
    }

    /** The behaviors and sensors that consume a POI search at once are unpatched. */
    public static boolean nativePoiCallers() {
        return poiCallers;
    }

    public static boolean nativePoiSections() {
        return poiSections;
    }

    public static boolean nativeSecondaryPoi() {
        return secondaryPoi;
    }

    /** No villager can be a villager's hostile, and nothing watches the scan that looks for one. */
    public static boolean vanillaHostileScan() {
        return VANILLA_HOSTILE_TABLE && hostileScan;
    }

    private static boolean present(String className) {
        try {
            Class.forName(className, false, BrainCompatibility.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError absent) {
            return false;
        }
    }
}
