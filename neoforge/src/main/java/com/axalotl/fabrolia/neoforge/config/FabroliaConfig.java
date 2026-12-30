package com.axalotl.fabrolia.neoforge.config;

import com.electronwill.nightconfig.core.CommentedConfig;
import com.electronwill.nightconfig.core.UnmodifiableConfig;
import com.electronwill.nightconfig.toml.TomlParser;
import net.neoforged.fml.config.ModConfigs;
import net.neoforged.neoforge.common.ModConfigSpec;

import java.io.IOException;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static com.axalotl.fabrolia.common.config.FabroliaConfig.*;

/**
 * NeoForge ModConfigSpec persistence for {@link com.axalotl.fabrolia.common.config.FabroliaConfig}.
 * Keep keys in parity with Fabric and preserve table names (core, subsystems, regions, islands).
 */
public class FabroliaConfig {
    public static final String FILE_NAME = "fabrolia.toml";
    public static final ModConfigSpec SPEC;
    private static final ModConfigSpec.Builder BUILDER = new ModConfigSpec.Builder();

    private static final ModConfigSpec.BooleanValue disabled;
    private static final ModConfigSpec.IntValue maxThreads;
    private static final ModConfigSpec.IntValue threadPriority;
    private static final ModConfigSpec.ConfigValue<List<? extends String>> synchronizedEntities;

    private static final ModConfigSpec.BooleanValue fabroliaSpawnLocalCapReservation;
    private static final ModConfigSpec.BooleanValue enableFabroliaVmpTracking;

    private static final ModConfigSpec.BooleanValue enableRegionThreading;
    private static final ModConfigSpec.BooleanValue enablePlayerTickActor;
    private static final ModConfigSpec.IntValue regionWorkerCount;
    private static final ModConfigSpec.ConfigValue<String> regionWorkerCores;

    private static final ModConfigSpec.BooleanValue islandEntityParallel;
    private static final ModConfigSpec.BooleanValue islandCrowdParallel;
    private static final ModConfigSpec.BooleanValue islandModdedMobs;
    private static final ModConfigSpec.ConfigValue<List<? extends String>> islandModdedMobExclusions;
    private static final ModConfigSpec.BooleanValue fabroliaCrossDimCoupling;

    static {
        BUILDER.push("core");
        disabled = BUILDER.comment("true = Fabrolia stays loaded but everything runs as vanilla. Runtime: /fabrolia config toggle.")
                .define("disabled", com.axalotl.fabrolia.common.config.FabroliaConfig.disabled);
        maxThreads = BUILDER.comment("Threads of the helper pool. -1 = number of cores.")
                .defineInRange("maxThreads", com.axalotl.fabrolia.common.config.FabroliaConfig.maxThreads, -1, Integer.MAX_VALUE);
        threadPriority = BUILDER.comment("OS priority of the worker threads (1..10).")
                .defineInRange("threadPriority", com.axalotl.fabrolia.common.config.FabroliaConfig.threadPriority, Thread.MIN_PRIORITY, Thread.MAX_PRIORITY);
        synchronizedEntities = BUILDER.comment("Entity types ticked serially, 'minecraft:zombie' or 'minecraft:*'. Only used with enableRegionThreading=false.")
                .defineListAllowEmpty(
                        "synchronizedEntities",
                        () -> new ArrayList<>(com.axalotl.fabrolia.common.config.FabroliaConfig.synchronizedEntities),
                        () -> "",
                        obj -> obj instanceof String
                );
        BUILDER.pop();

        BUILDER.push("subsystems");
        fabroliaSpawnLocalCapReservation = BUILDER.comment("Parallel spawning reserves a pack's slots in the per-player mob cap. false = vanilla approval. Runtime: /fabrolia regions localcapreserve on|off.")
                .define("fabroliaSpawnLocalCapReservation", com.axalotl.fabrolia.common.config.FabroliaConfig.fabroliaSpawnLocalCapReservation);
        enableFabroliaVmpTracking = BUILDER.comment("Run VMP's entity tracking on the Fabrolia pool. No effect without VMP. Runtime: /fabrolia config setFabroliaVmpTracking.")
                .define("enableFabroliaVmpTracking", com.axalotl.fabrolia.common.config.FabroliaConfig.enableFabroliaVmpTracking);
        BUILDER.pop();

        BUILDER.push("regions");
        enableRegionThreading = BUILDER.comment("Tick islands on worker threads. Runtime: /fabrolia regions on|off.")
                .define("enableRegionThreading", com.axalotl.fabrolia.common.config.FabroliaConfig.enableRegionThreading);
        enablePlayerTickActor = BUILDER.comment("Players tick on their own island. Runtime: /fabrolia regions playerticks on|off.")
                .define("enablePlayerTickActor", com.axalotl.fabrolia.common.config.FabroliaConfig.enablePlayerTickActor);
        regionWorkerCount = BUILDER.comment("Region worker threads. -1 = cores minus 2.")
                .defineInRange("regionWorkerCount", com.axalotl.fabrolia.common.config.FabroliaConfig.regionWorkerCount, -1, Integer.MAX_VALUE);
        regionWorkerCores = BUILDER.comment("Region worker placement: cache (default, Linux L3 groups) or off. Requires a restart.")
                .define("regionWorkerCores", com.axalotl.fabrolia.common.config.FabroliaConfig.regionWorkerCores,
                        value -> "cache".equals(value) || "off".equals(value));
        BUILDER.pop();

        BUILDER.push("islands");
        islandEntityParallel = BUILDER.comment("Parallelize dense entity calculations. Entity ticks stay in vanilla order. Runtime: /fabrolia regions islandentities vanilla|parallel.")
                .define("islandEntityParallel", com.axalotl.fabrolia.common.config.FabroliaConfig.islandEntityParallel);
        islandCrowdParallel = BUILDER.comment("Tick vanilla mobs together using start-of-wave neighbours and per-turn randomness. On by default; requires a restart.")
                .define("islandCrowdParallel", com.axalotl.fabrolia.common.config.FabroliaConfig.islandCrowdParallel);
        islandModdedMobs = BUILDER.comment("Experimental: tick modded mobs on their island. On by default. Requires a restart.")
                .define("islandModdedMobs", com.axalotl.fabrolia.common.config.FabroliaConfig.islandModdedMobs);
        islandModdedMobExclusions = BUILDER.comment("Keep a mob type (example:crab) or every type from a mod (example:*) on Main. Requires a restart.")
                .defineListAllowEmpty("islandModdedMobExclusions", List::of, () -> "", obj -> obj instanceof String);
        fabroliaCrossDimCoupling = BUILDER.comment("Overworld and Nether islands that overlap share one clock anchor and the lower TPS. Runtime: /fabrolia regions crossdim on|off.")
                .define("fabroliaCrossDimCoupling", com.axalotl.fabrolia.common.config.FabroliaConfig.fabroliaCrossDimCoupling);
        BUILDER.pop();

        SPEC = BUILDER.build();
        LOGGER.info("Configuration initialized.");
    }

    public static void loadConfig() {
        com.axalotl.fabrolia.common.config.FabroliaConfig.disabled = disabled.get();
        com.axalotl.fabrolia.common.config.FabroliaConfig.maxThreads = maxThreads.get();
        com.axalotl.fabrolia.common.config.FabroliaConfig.threadPriority = threadPriority.get();

        com.axalotl.fabrolia.common.config.FabroliaConfig.fabroliaSpawnLocalCapReservation = fabroliaSpawnLocalCapReservation.get();
        com.axalotl.fabrolia.common.config.FabroliaConfig.enableFabroliaVmpTracking = enableFabroliaVmpTracking.get();

        com.axalotl.fabrolia.common.config.FabroliaConfig.enableRegionThreading = enableRegionThreading.get();
        com.axalotl.fabrolia.common.config.FabroliaConfig.enablePlayerTickActor = enablePlayerTickActor.get();
        com.axalotl.fabrolia.common.config.FabroliaConfig.regionWorkerCount = regionWorkerCount.get();
        com.axalotl.fabrolia.common.config.FabroliaConfig.regionWorkerCores = regionWorkerCores.get();

        com.axalotl.fabrolia.common.config.FabroliaConfig.islandEntityParallel = islandEntityParallel.get();
        com.axalotl.fabrolia.common.config.FabroliaConfig.islandCrowdParallel = islandCrowdParallel.get();
        com.axalotl.fabrolia.common.config.FabroliaConfig.islandModdedMobs = islandModdedMobs.get();
        com.axalotl.fabrolia.common.config.FabroliaConfig.islandModdedMobExclusions = Set.copyOf(islandModdedMobExclusions.get());
        com.axalotl.fabrolia.common.config.FabroliaConfig.fabroliaCrossDimCoupling = fabroliaCrossDimCoupling.get();

        List<? extends String> entries = synchronizedEntities.get();
        Set<String> entities = new HashSet<>();
        if (!entries.isEmpty()) entities.addAll(entries);
        com.axalotl.fabrolia.common.config.FabroliaConfig.synchronizedEntities = entities;
        com.axalotl.fabrolia.common.config.FabroliaConfig.onConfigLoaded();
    }

    /**
     * Reads the file and applies it. NeoForge itself reads the file again only when its file watcher
     * reports a change: some time later, on some file systems never. A missing or invalid value
     * becomes its default, as in NeoForge's own load; an unreadable file changes nothing.
     */
    public static void reloadConfig() {
        CommentedConfig onDisk;
        try (Reader file = Files.newBufferedReader(ModConfigs.getFileMap().get(FILE_NAME).getFullPath())) {
            onDisk = new TomlParser().parse(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        SPEC.correct(onDisk);
        setValues(SPEC.getValues(), onDisk);
        loadConfig();
    }

    @SuppressWarnings("unchecked")
    private static void setValues(UnmodifiableConfig values, UnmodifiableConfig onDisk) {
        for (Object node : values.valueMap().values()) {
            if (node instanceof ModConfigSpec.ConfigValue<?> value) {
                ((ModConfigSpec.ConfigValue<Object>) value).set(onDisk.get(value.getPath()));
            } else if (node instanceof UnmodifiableConfig table) {
                setValues(table, onDisk);
            }
        }
    }

    public static void saveConfig() {
        disabled.set(com.axalotl.fabrolia.common.config.FabroliaConfig.disabled);
        maxThreads.set(com.axalotl.fabrolia.common.config.FabroliaConfig.maxThreads);
        threadPriority.set(com.axalotl.fabrolia.common.config.FabroliaConfig.threadPriority);

        fabroliaSpawnLocalCapReservation.set(com.axalotl.fabrolia.common.config.FabroliaConfig.fabroliaSpawnLocalCapReservation);
        enableFabroliaVmpTracking.set(com.axalotl.fabrolia.common.config.FabroliaConfig.enableFabroliaVmpTracking);

        enableRegionThreading.set(com.axalotl.fabrolia.common.config.FabroliaConfig.enableRegionThreading);
        enablePlayerTickActor.set(com.axalotl.fabrolia.common.config.FabroliaConfig.enablePlayerTickActor);
        regionWorkerCount.set(com.axalotl.fabrolia.common.config.FabroliaConfig.regionWorkerCount);
        regionWorkerCores.set(com.axalotl.fabrolia.common.config.FabroliaConfig.regionWorkerCores);

        islandEntityParallel.set(com.axalotl.fabrolia.common.config.FabroliaConfig.islandEntityParallel);
        islandCrowdParallel.set(com.axalotl.fabrolia.common.config.FabroliaConfig.islandCrowdParallel);
        islandModdedMobs.set(com.axalotl.fabrolia.common.config.FabroliaConfig.islandModdedMobs);
        islandModdedMobExclusions.set(new ArrayList<>(com.axalotl.fabrolia.common.config.FabroliaConfig.islandModdedMobExclusions));
        fabroliaCrossDimCoupling.set(com.axalotl.fabrolia.common.config.FabroliaConfig.fabroliaCrossDimCoupling);

        synchronizedEntities.set(new ArrayList<>(com.axalotl.fabrolia.common.config.FabroliaConfig.synchronizedEntities));

        SPEC.save();
        com.axalotl.fabrolia.common.config.FabroliaConfig.onConfigLoaded();
    }
}
