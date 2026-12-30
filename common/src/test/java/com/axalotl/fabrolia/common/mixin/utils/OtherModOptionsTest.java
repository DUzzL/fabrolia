package com.axalotl.fabrolia.common.mixin.utils;

import com.axalotl.fabrolia.common.compat.OtherModOptions;
import com.axalotl.fabrolia.common.testsupport.TestAsm;
import com.google.gson.JsonParser;
import net.caffeinemc.mods.lithium.common.LithiumMixinPlugin;
import net.caffeinemc.mods.lithium.common.config.LithiumConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;

import static com.axalotl.fabrolia.common.testsupport.TestSources.repoSource;
import static com.axalotl.fabrolia.common.testsupport.TestSources.section;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An owner can switch off single optimisations of Lithium and VMP. The server did not start with 17 of
 * Lithium's options and one of VMP's, because Fabrolia only asked whether the mod is installed. These
 * tests ask the real Lithium plugin of the test class path.
 */
class OtherModOptionsTest {

    private static final String LITHIUM = "net.caffeinemc.mods.lithium.mixin.";
    private static final String FABROLIA = "com.axalotl.fabrolia.common.mixin.lithium.";

    /** Every option that stopped the start, with the companions that have to stay out. */
    private static final Map<String, Set<String>> STOPPED_THE_START = Map.ofEntries(
            Map.entry("mixin.ai", Set.of("BrainMemoryCounterMixin", "BrainMemoryBumpMixin", "PoiStorageMixin",
                    "PoiSectionSnapshotMixin", "PoiTakeAtMixin")),
            Map.entry("mixin.ai.poi", Set.of("PoiStorageMixin", "PoiSectionSnapshotMixin", "PoiTakeAtMixin")),
            Map.entry("mixin.ai.task", Set.of("BrainMemoryCounterMixin", "BrainMemoryBumpMixin")),
            Map.entry("mixin.ai.task.memory_changes", Set.of("BrainMemoryCounterMixin", "BrainMemoryBumpMixin")),
            Map.entry("mixin.block", Set.of("HopperSleepMixin")),
            Map.entry("mixin.block.hopper", Set.of("HopperSleepMixin")),
            Map.entry("mixin.world.block_entity_ticking.world_border", Set.of("BlockTickingMixin")),
            Map.entry("mixin.chunk", Set.of("InBlockStateMixin", "ClassGroupFilterableListMixin")),
            Map.entry("mixin.chunk.entity_class_groups",
                    Set.of("InBlockStateMixin", "ClassGroupFilterableListMixin")),
            Map.entry("mixin.entity", Set.of("InBlockStateMixin")),
            Map.entry("mixin.entity.collisions", Set.of("InBlockStateMixin")),
            Map.entry("mixin.entity.collisions.unpushable_cramming", Set.of("InBlockStateMixin")),
            Map.entry("mixin.util.block_entity_retrieval", Set.of("LevelActorThreadMixin", "HopperSleepMixin")),
            Map.entry("mixin.util.data_storage",
                    Set.of("HopperSleepMixin", "EntitySectionMixin", "EntityMovementTrackerMixin")),
            Map.entry("mixin.util.entity_movement_tracking",
                    Set.of("HopperSleepMixin", "EntitySectionMixin", "EntityMovementTrackerMixin")),
            Map.entry("mixin.util.entity_section_position",
                    Set.of("HopperSleepMixin", "EntitySectionMixin", "EntityMovementTrackerMixin")),
            Map.entry("mixin.util.inventory_change_listening", Set.of("HopperSleepMixin")),
            Map.entry("mixin.util.item_component_and_count_tracking", Set.of("HopperSleepMixin")));

    @AfterEach
    void forgetTheOptions() throws Exception {
        lithiumOptions(null);
    }

    @Test
    void aSwitchedOffOptimisationKeepsItsCompanionsOut() throws Exception {
        for (Map.Entry<String, Set<String>> option : STOPPED_THE_START.entrySet()) {
            lithiumOptions(option.getKey());
            Set<String> expected = new TreeSet<>();
            option.getValue().forEach(name -> expected.add("FabroliaLithium" + name));
            assertEquals(expected, new TreeSet<>(cancelledCompanions()), option.getKey() + "=false");
        }
    }

    @Test
    void withTheDefaultOptionsNoCompanionStaysOut() throws Exception {
        lithiumOptions("");
        assertEquals(List.of(), cancelledCompanions());
    }

    @Test
    void aPluginThatCannotBeAskedCountsAsEnabled() throws Exception {
        lithiumOptions(null); // before the plugin loaded its options it throws
        assertTrue(OtherModOptions.lithiumApplies("block.hopper.HopperBlockEntityMixin"));
        assertTrue(OtherModOptions.vmpApplies("playerwatching.optimize_nearby_entity_tracking_lookups.Any"),
                "VMP's options need Fabric Loader, which the test class path does not have");
    }

    /** The table names, for every companion, the Lithium mixin that really has what the companion hooks. */
    @Test
    void theTableNamesTheProviderOfWhatACompanionHooks() throws Exception {
        for (Map.Entry<String, String> entry : MixinCanceller.LITHIUM_COMPANIONS.entrySet()) {
            ClassNode companion = node(FABROLIA + entry.getKey());
            ClassNode provider = node(LITHIUM + entry.getValue());
            Set<String> methods = new HashSet<>();
            for (MethodNode method : provider.methods) methods.add(method.name);
            for (String hooked : hookedLithiumMethods(companion)) {
                assertTrue(methods.contains(hooked), entry.getKey() + " hooks " + hooked + ", not in " + provider.name);
            }
            Set<String> fields = new HashSet<>();
            for (FieldNode field : provider.fields) fields.add(field.name);
            if (entry.getKey().equals("FabroliaLithiumHopperSleepMixin")) {
                List<String> stamps = companion.fields.stream().map(field -> field.name).toList();
                assertEquals(3, stamps.size());
                assertTrue(fields.containsAll(stamps));
            }
        }
        String feet = new String(TestAsm.readClassBytes((FABROLIA + "FabroliaLithiumInBlockStateMixin")
                .replace('.', '/')), StandardCharsets.ISO_8859_1);
        assertTrue(feet.contains(LITHIUM + MixinCanceller.LITHIUM_COMPANIONS.get("FabroliaLithiumInBlockStateMixin")));
        MixinCanceller canceller = new MixinCanceller();
        for (String replaced : List.of("FabroliaLithiumClassGroupFilterableListMixin", "FabroliaLithiumEntitySectionMixin")) {
            assertTrue(canceller.shouldCancel(List.of(), LITHIUM + MixinCanceller.LITHIUM_COMPANIONS.get(replaced)),
                    replaced + " takes the place of a mixin Fabrolia cancels");
        }
    }

    /** A new Lithium mixin has to be looked at: either it has a provider, or it needs none. */
    @Test
    void everyLithiumMixinOfTheConfigIsAccountedFor() throws Exception {
        Set<String> needNoOption = Set.of("FabroliaLithiumInternerMixin", "LithiumGameEventDispatcherStorage",
                "FabroliaLithiumCrowdCountsMixin", "FabroliaLithiumCrowdRebindMixin",
                "LithiumServerLevel", "ReferenceMaskedListMixin");
        Set<String> known = new TreeSet<>(MixinCanceller.LITHIUM_COMPANIONS.keySet());
        known.addAll(needNoOption);
        Set<String> configured = new TreeSet<>();
        try (InputStream in = getClass().getResourceAsStream("/fabrolia.common.mixins.json")) {
            for (var mixin : JsonParser.parseString(new String(in.readAllBytes(), StandardCharsets.UTF_8))
                    .getAsJsonObject().getAsJsonArray("mixins")) {
                if (mixin.getAsString().startsWith("lithium.")) {
                    configured.add(mixin.getAsString().substring("lithium.".length()));
                }
            }
        }
        assertEquals(configured, known);
        String query = section(repoSource("common/src/main/java/com/axalotl/fabrolia/common/mixin/lithium/"
                + "LithiumServerLevel.java"), "fabrolia$getPushableEntitiesOrNull(", "\n    }\n");
        int missing = query.indexOf("if (WorldHelper.CUSTOM_TYPE_FILTERABLE_LIST_DISABLED)");
        assertTrue(missing > 0 && missing < query.indexOf("getEntitiesOfEntityGroupWithoutDragonPieces("),
                "without the class groups the index is not there and vanilla's query has to run");
    }

    /** The optimisation another mod's access widener opened must not be closed again: that stopped the start. */
    @Test
    void theOverwrittenSpawnMethodsNarrowNothing() throws Exception {
        ClassNode spawnState = node("com.axalotl.fabrolia.common.mixin.entity.spawn.SpawnStateMixin");
        for (String name : List.of("canSpawn", "afterSpawn")) {
            MethodNode method = spawnState.methods.stream().filter(m -> m.name.equals(name)).findFirst().orElseThrow();
            assertTrue((method.access & Opcodes.ACC_PUBLIC) != 0, name);
        }
    }

    private static List<String> cancelledCompanions() {
        MixinCanceller canceller = new MixinCanceller();
        assertFalse(canceller.shouldCancel(List.of(), LITHIUM + "util.accessors.LevelAccessor"));
        return MixinCanceller.LITHIUM_COMPANIONS.keySet().stream()
                .filter(name -> canceller.shouldCancel(List.of(), FABROLIA + name)).toList();
    }

    /**
     * Gives Lithium's plugin its default options with one switched off.
     *
     * @param off the option; empty for none, null for "not loaded yet"
     */
    private static void lithiumOptions(String off) throws Exception {
        LithiumConfig config = null;
        if (off != null) {
            Constructor<LithiumConfig> defaults = LithiumConfig.class.getDeclaredConstructor();
            defaults.setAccessible(true);
            config = defaults.newInstance();
            Properties file = new Properties();
            if (!off.isEmpty()) file.setProperty(off, "false");
            call(config, "readProperties", Properties.class, file);
            Method dependencies = LithiumConfig.class.getDeclaredMethod("applyDependencies");
            dependencies.setAccessible(true);
            dependencies.invoke(config);
        }
        Field field = LithiumMixinPlugin.class.getDeclaredField("CONFIG");
        field.setAccessible(true);
        field.set(null, config);
    }

    private static void call(Object target, String name, Class<?> type, Object argument) throws Exception {
        Method method = target.getClass().getDeclaredMethod(name, type);
        method.setAccessible(true);
        method.invoke(target, argument);
    }

    private static ClassNode node(String name) throws Exception {
        return TestAsm.readClass(TestAsm.readClassBytes(name.replace('.', '/')));
    }

    /** The names behind {@code method = "lithium$..."} in the injectors of a mixin. */
    private static Set<String> hookedLithiumMethods(ClassNode mixin) {
        Set<String> names = new HashSet<>();
        for (MethodNode method : mixin.methods) {
            List<AnnotationNode> annotations = new ArrayList<>();
            if (method.visibleAnnotations != null) annotations.addAll(method.visibleAnnotations);
            if (method.invisibleAnnotations != null) annotations.addAll(method.invisibleAnnotations);
            for (AnnotationNode annotation : annotations) {
                for (int i = 0; annotation.values != null && i < annotation.values.size(); i += 2) {
                    if (!annotation.values.get(i).equals("method")) continue;
                    for (Object value : (List<?>) annotation.values.get(i + 1)) {
                        String target = value.toString();
                        if (target.startsWith("lithium$")) names.add(target.replaceAll("\\(.*", ""));
                    }
                }
            }
        }
        return names;
    }
}
