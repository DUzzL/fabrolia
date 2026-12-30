package com.axalotl.fabrolia.common.config;

import com.axalotl.fabrolia.common.regions.RegionScheduler;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public class FabroliaConfig {
    public static final Logger LOGGER = LoggerFactory.getLogger(FabroliaConfig.class);

    // volatile: read on region workers every tick, written on Main by commands.
    public static volatile boolean disabled = false;
    public static int maxThreads = -1;
    public static int threadPriority = Thread.NORM_PRIORITY - 1;
    public static boolean enableFabroliaSpawn = true;
    public static boolean enableFabroliaRandomTicks = true;
    public static boolean enableFabroliaVmpTracking = true;
    public static boolean enableFabroliaDespawn = true;
    public static volatile boolean enableRegionThreading = true;
    /**
     * Persisted operator preference for autonomous per-island player ticks.
     * Separate from the runtime gate in {@code RegionalPlayerEntityTicksV2}, which still fails
     * closed when prerequisites are unavailable; synchronous region threading ignores it.
     */
    public static volatile boolean enablePlayerTickActor = true;
    /**
     * Defers block-state writes and neighbor updates that cross out of a worker's claimed region
     * to main after the phase barrier, preventing cascades reaching same-color regions from racing.
     */
    public static boolean fabroliaRedstoneCrossRegionGuard = true;

    public static int regionWorkerCount = -1;
    public static String regionWorkerCores = "cache";
    /** Event-driven region scheduler (false restores legacy group dispatch). */
    public static boolean regionEventScheduler = true;
    /** Split dense entity calculations across shared workers; sampled once per island unit. */
    public static volatile boolean islandEntityParallel = true;
    // Inlined by the mixin selector before the loader initializes the runtime configuration.
    public static final boolean DEFAULT_ISLAND_CROWD_PARALLEL = true;
    /** Requested at the next process start; mixins cannot be installed by a config reload. */
    public static volatile boolean islandCrowdParallel = DEFAULT_ISLAND_CROWD_PARALLEL;
    public static volatile boolean islandModdedMobs = true;
    public static volatile Set<String> islandModdedMobExclusions = Set.of();
    /** Couples linked Overworld/Nether islands to one deadline anchor and lower-TPS-wins cadence. */
    public static volatile boolean fabroliaCrossDimCoupling = true;
    /**
     * Reserves a pack's slots in local per-player mob caps at chunk-pass approval and returns
     * unconsumed slots at pack end. Off restores plain vanilla approval and lets a reservation-blind
     * native local-cap arena attach.
     */
    public static volatile boolean fabroliaSpawnLocalCapReservation = true;

    // Session-only forensic latch set before fail-stop (or by debugTrip).
    public static volatile boolean asyncFailClosedTripped = false;

    public static Set<String> synchronizedEntities = getDefaultSynchronizedEntities();

    // Immutable per-generation policy so in-flight readers cannot repopulate a new policy's cache.
    private static volatile SynchronizationPolicy synchronizationPolicy =
            new SynchronizationPolicy(Set.of(), Set.of());

    private static final class SynchronizationPolicy {
        final Set<String> exactEntities;
        final Set<String> namespaceWildcards;
        final Map<Identifier, Boolean> cache = new ConcurrentHashMap<>();

        SynchronizationPolicy(Set<String> exactEntities, Set<String> namespaceWildcards) {
            this.exactEntities = Set.copyOf(exactEntities);
            this.namespaceWildcards = Set.copyOf(namespaceWildcards);
        }

        boolean matches(Identifier id) {
            Boolean cached = cache.get(id);
            if (cached != null) return cached;
            boolean result = exactEntities.contains(id.toString())
                    || namespaceWildcards.contains(id.getNamespace());
            cache.put(id, result);
            return result;
        }
    }

    public static Set<String> getDefaultSynchronizedEntities() {
        return new HashSet<>(Set.of(
                "minecraft:tnt",
                "minecraft:item",
                "minecraft:experience_orb"
        ));
    }

    public static int getParallelism() {
        int cores = Runtime.getRuntime().availableProcessors();
        if (maxThreads <= 0) return cores;
        return Math.min(cores, maxThreads);
    }

    public static int getThreadPriority() {
        return Math.clamp(threadPriority, Thread.MIN_PRIORITY, Thread.MAX_PRIORITY);
    }

    public static int getRegionWorkerCount() {
        int cores = Runtime.getRuntime().availableProcessors();
        // Explicit override is not clamped to core count (modest oversubscription hides chunk waits).
        if (regionWorkerCount > 0) return Math.min(64, regionWorkerCount);
        // Leave 2 cores for main + network; avoid hard caps below hot-region count (workers idle-park).
        return Math.max(1, cores - 2);
    }

    /** Stays true while the scheduler drains after {@code enableRegionThreading} is turned off. */
    public static boolean useRegionColorGate() {
        return enableRegionThreading || RegionScheduler.isActive();
    }

    public static boolean isNamespaceWildcard(String input) {
        if (input == null) return false;
        int colon = input.indexOf(':');
        if (colon <= 0) return false;
        return input.substring(colon + 1).equals("*");
    }

    public static boolean existsNamespace(String namespace) {
        for (Identifier id : BuiltInRegistries.ENTITY_TYPE.keySet()) {
            if (id.getNamespace().equals(namespace)) return true;
        }
        return false;
    }

    public static boolean matchesExistingNamespaceWildcard(String input) {
        if (!isNamespaceWildcard(input)) return false;
        String ns = input.substring(0, input.indexOf(':'));
        return existsNamespace(ns);
    }

    public static void syncEntity(String entity) {
        if (synchronizedEntities.add(entity)) {
            rebuildCaches();
            LOGGER.info("Added sync entity: {}", entity);
        } else {
            LOGGER.warn("Entity already synchronized: {}", entity);
        }
    }

    public static void removeEntity(String entity) {
        if (synchronizedEntities.remove(entity)) {
            rebuildCaches();
            LOGGER.info("Removed sync entity: {}", entity);
        } else {
            LOGGER.warn("Entity not found: {}", entity);
        }
    }

    private static void rebuildCaches() {
        Set<String> exactEntities = new HashSet<>();
        Set<String> namespaceWildcards = new HashSet<>();

        for (String entry : synchronizedEntities) {
            if (isNamespaceWildcard(entry)) {
                String ns = entry.substring(0, entry.indexOf(':'));
                namespaceWildcards.add(ns);
            } else {
                exactEntities.add(entry);
            }
        }
        synchronizationPolicy = new SynchronizationPolicy(exactEntities, namespaceWildcards);
    }

    public static boolean isEntitySynchronized(Identifier entityId) {
        return synchronizationPolicy.matches(entityId);
    }

    public static void onConfigLoaded() {
        rebuildCaches();
        LOGGER.info("Configuration loaded.");
    }

    public static void clearCaches() {
        synchronizationPolicy.cache.clear();
    }
}
