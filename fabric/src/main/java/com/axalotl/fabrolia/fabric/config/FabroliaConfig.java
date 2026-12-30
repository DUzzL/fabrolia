package com.axalotl.fabrolia.fabric.config;

import com.electronwill.nightconfig.core.CommentedConfig;
import com.electronwill.nightconfig.core.file.CommentedFileConfig;
import com.electronwill.nightconfig.core.io.WritingMode;
import net.fabricmc.loader.api.FabricLoader;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

import static com.axalotl.fabrolia.common.config.FabroliaConfig.*;

/**
 * Fabric TOML persistence for {@link com.axalotl.fabrolia.common.config.FabroliaConfig}.
 * Keep {@link #ENTRIES} in sync with common config flags and commands.
 */
public class FabroliaConfig {

    private static final Supplier<CommentedFileConfig> configSupplier =
            () -> CommentedFileConfig.builder(
                            FabricLoader.getInstance().getConfigDir().resolve("fabrolia.toml"))
                    .preserveInsertionOrder()
                    .sync()
                    // Atomic replace prevents truncated TOML on crash during command-time saves.
                    .writingMode(WritingMode.REPLACE_ATOMIC)
                    .build();

    private static CommentedFileConfig CONFIG;

    private static String banner(String title) {
        return "\n── " + title + " ──\n";
    }

    private interface Entry {
        String key();
        String comment();
        Object read();
        void write(Object value);
    }

    private static Entry bool(String key, String section, String desc,
                              BooleanSupplier get, Consumer<Boolean> set) {
        String comment = section != null ? section + desc : desc;
        return new Entry() {
            public String key() { return key; }
            public String comment() { return comment; }
            public Object read() { return get.getAsBoolean(); }
            public void write(Object v) { if (v instanceof Boolean b) set.accept(b); }
        };
    }

    private static Entry intEntry(String key, String section, String desc,
                                  IntSupplier get, IntConsumer set) {
        String comment = section != null ? section + desc : desc;
        return new Entry() {
            public String key() { return key; }
            public String comment() { return comment; }
            public Object read() { return get.getAsInt(); }
            public void write(Object v) { if (v instanceof Number n) set.accept(n.intValue()); }
        };
    }

    private static Entry stringList(String key, String section, String desc,
                                    Supplier<List<String>> get, Consumer<List<String>> set) {
        String comment = section != null ? section + desc : desc;
        return new Entry() {
            public String key() { return key; }
            public String comment() { return comment; }
            public Object read() { return get.get(); }
            public void write(Object v) {
                if (!(v instanceof List<?> l)) return;
                List<String> strings = new ArrayList<>(l.size());
                for (Object item : l) {
                    if (item instanceof String s) strings.add(s);
                    else LOGGER.warn("Ignoring non-string entry {} in config key {}", item, key);
                }
                set.accept(strings);
            }
        };
    }

    private static final List<Entry> ENTRIES = buildSchema();

    private static List<Entry> buildSchema() {
        List<Entry> e = new ArrayList<>();

        e.add(bool("disabled", banner("Core"),
                "true = Fabrolia stays loaded but everything runs as vanilla. Runtime: /fabrolia config toggle.",
                () -> disabled, v -> disabled = v));
        e.add(intEntry("maxThreads", null,
                "Threads of the helper pool. -1 = number of cores.",
                () -> maxThreads, v -> maxThreads = v));
        e.add(intEntry("threadPriority", null,
                "OS priority of the worker threads (1..10).",
                () -> threadPriority, v -> threadPriority = v));
        e.add(stringList("synchronizedEntities", null,
                "Entity types ticked serially, 'minecraft:zombie' or 'minecraft:*'. Only used with enableRegionThreading=false.",
                () -> new ArrayList<>(synchronizedEntities),
                v -> synchronizedEntities = new HashSet<>(v)));

        e.add(bool("enableRegionThreading", banner("Regions"),
                "Tick islands on worker threads. Runtime: /fabrolia regions on|off.",
                () -> enableRegionThreading, v -> enableRegionThreading = v));
        e.add(bool("enablePlayerTickActor", null,
                "Players tick on their own island. Runtime: /fabrolia regions playerticks on|off.",
                () -> enablePlayerTickActor, v -> enablePlayerTickActor = v));
        e.add(intEntry("regionWorkerCount", null,
                "Region worker threads. -1 = cores minus 2.",
                () -> regionWorkerCount, v -> regionWorkerCount = v));
        e.add(new Entry() {
            public String key() { return "regionWorkerCores"; }
            public String comment() { return "Region worker placement: cache (default, Linux L3 groups) or off. Requires a restart."; }
            public Object read() { return regionWorkerCores; }
            public void write(Object value) { regionWorkerCores = "cache".equals(value) ? "cache" : "off"; }
        });
        e.add(bool("islandEntityParallel", null,
                "Parallelize dense entity calculations. Entity ticks stay in vanilla order. Runtime: /fabrolia regions islandentities vanilla|parallel.",
                () -> islandEntityParallel, v -> islandEntityParallel = v));
        e.add(bool("islandCrowdParallel", null,
                "Tick vanilla mobs together using start-of-wave neighbours and per-turn randomness. On by default; requires a restart.",
                () -> islandCrowdParallel, v -> islandCrowdParallel = v));
        e.add(bool("islandModdedMobs", null,
                "Experimental: tick modded mobs on their island. On by default. Requires a restart.",
                () -> islandModdedMobs, v -> islandModdedMobs = v));
        e.add(stringList("islandModdedMobExclusions", null,
                "Keep a mob type (example:crab) or every type from a mod (example:*) on Main. Requires a restart.",
                () -> new ArrayList<>(islandModdedMobExclusions), v -> islandModdedMobExclusions = Set.copyOf(v)));
        e.add(bool("fabroliaCrossDimCoupling", null,
                "Overworld and Nether islands that overlap share one clock anchor and the lower TPS. Runtime: /fabrolia regions crossdim on|off.",
                () -> fabroliaCrossDimCoupling, v -> fabroliaCrossDimCoupling = v));

        e.add(bool("fabroliaSpawnLocalCapReservation", banner("Compatibility"),
                "Parallel spawning reserves a pack's slots in the per-player mob cap. false = vanilla approval. Runtime: /fabrolia regions localcapreserve on|off.",
                () -> fabroliaSpawnLocalCapReservation, v -> fabroliaSpawnLocalCapReservation = v));
        e.add(bool("enableFabroliaVmpTracking", null,
                "Run VMP's entity tracking on the Fabrolia pool. No effect without VMP. Runtime: /fabrolia config setFabroliaVmpTracking.",
                () -> enableFabroliaVmpTracking, v -> enableFabroliaVmpTracking = v));

        return e;
    }

    private static final Set<String> VALID_KEYS = computeValidKeys();

    private static Set<String> computeValidKeys() {
        Set<String> keys = new HashSet<>();
        for (Entry entry : ENTRIES) keys.add(entry.key());
        return keys;
    }

    public static void init() {
        LOGGER.info("Initializing Fabrolia Config...");
        CONFIG = configSupplier.get();

        if (!CONFIG.getFile().exists()) {
            LOGGER.warn("Configuration not found. Creating defaults...");
        } else {
            CONFIG.load();
            loadConfigValues();
        }
        try {
            saveConfig();
        } catch (RuntimeException unwritable) {
            // A read-only config folder is normal in containers: the values are read, and
            // only the tidied file is missing.
            LOGGER.warn("config/fabrolia.toml could not be written: {}", unwritable.toString());
        }
        com.axalotl.fabrolia.common.config.FabroliaConfig.onConfigLoaded();
    }

    public static void saveConfig() {
        // Strip out any stale keys before rewriting — entries removed from
        // the schema will not silently linger in the file.
        removeUnusedKeys();
        for (Entry entry : ENTRIES) {
            CONFIG.set(entry.key(), entry.read());
            CONFIG.setComment(entry.key(), entry.comment());
        }
        CONFIG.save();
        LOGGER.info("Configuration saved.");
    }

    /** Reads the user's values. {@link #init} writes the file once afterwards
     *  through {@link #saveConfig}, which also drops stale keys, restores our
     *  comments and applies the safety invariants. */
    private static void loadConfigValues() {
        // asyncIslands left the config file; saveConfig drops the stale key, so say so once.
        if (CONFIG.get("asyncIslands") != null) {
            LOGGER.warn("Ignoring obsolete asyncIslands setting. Islands always tick independently.");
        }
        for (Entry entry : ENTRIES) {
            Object value = CONFIG.get(entry.key());
            if (value != null) {
                entry.write(value);
            }
        }
    }

    private static void removeUnusedKeys() {
        List<String> keysToRemove = new ArrayList<>();
        for (CommentedConfig.Entry entry : CONFIG.entrySet()) {
            if (!VALID_KEYS.contains(entry.getKey())) {
                keysToRemove.add(entry.getKey());
            }
        }
        for (String key : keysToRemove) {
            CONFIG.remove(key);
            LOGGER.warn("Removed unused config key: {}", key);
        }
    }
}
