package com.axalotl.fabrolia.common.config;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.platform.PlatformUtils;
import com.axalotl.fabrolia.common.regions.CrowdRandom;
import com.axalotl.fabrolia.common.regions.LithiumBlockEntityTickTime;
import com.axalotl.fabrolia.common.regions.OrderIds;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.RegionalPlayerEntityTicksV2;
import com.axalotl.fabrolia.common.regions.SpawnProbe;
import com.axalotl.fabrolia.common.utils.C2meRegionalHolderCompatibility;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Server-wide availability, not the eligibility of an individual mob, chunk, packet or turn. */
public final class OptimizationStatuses {
    private static final Logger LOGGER = LoggerFactory.getLogger("Fabrolia");
    private static final String REGIONS_NOT_RUNNING = "region threading is not running";
    private static final String ISLANDS_NOT_RUNNING = "async islands are not running";
    private static final String SPAWN_LISTENERS = "NeoForge (neoforge) spawn attempt listeners are registered";
    private static final String SERVERCORE_DISTANCE = "ServerCore (servercore) controls random-tick distance";
    private static final String SERVERCORE_UNKNOWN = "ServerCore (servercore) random-tick distance setting could not be read";
    private static volatile boolean started;
    private static volatile String spawnMixins;
    private static volatile boolean spawnListeners;
    private static volatile String chunkBatchBlocker;
    private static volatile String randomTickListBlocker;
    private static volatile String lithiumBlocker;
    private static volatile String c2meProbeBlocker;
    private static volatile String vmpPairingBlocker;
    private static volatile String fastutilBlocker;

    private OptimizationStatuses() {}

    public enum Group {
        ISLANDS("Islands and regions"), MOBS("Mobs"), WORLD("World ticks"),
        PLAYERS("Players and network"), OTHER("Other");

        public final String title;

        Group(String title) {
            this.title = title;
        }
    }

    public enum Feature {
        REGIONS(Group.ISLANDS, "Region threading", "regional work runs on the server thread"),
        ASYNC(Group.ISLANDS, "Async islands", "islands no longer tick independently"),
        CROSS_DIMENSION(Group.ISLANDS, "Overworld–Nether coupling", "islands cannot share a clock"),
        ENTITY_CALCULATIONS(Group.MOBS, "Island entity calculations", "dense calculations use only the island owner"),
        PARALLEL_MOBS(Group.MOBS, "Parallel mob turns", "mob turns run on one worker per island"),
        SPAWN(Group.MOBS, "Main-lane spawning", "the main lane uses vanilla spawning and census"),
        SPAWN_HELP(Group.MOBS, "Island spawn probes", "idle workers cannot help with spawn attempts"),
        SPAWN_RESERVATION(Group.MOBS, "Spawn cap reservations", "spawn packs use vanilla cap admission"),
        FLAT_DESPAWN(Group.MOBS, "Flat-mode despawn", "despawn checks are not split among helper threads"),
        TRACKING(Group.MOBS, "VMP tracking", "VMP tracks entities without Fabrolia's helpers"),
        VMP_PAIRING(Group.MOBS, "VMP pairing refresh", "the VMP pairing refresh is unavailable"),
        RANDOM_TICKS(Group.WORLD, "Main-lane random ticks", "the server thread runs its random ticks serially"),
        RANDOM_TICK_HELP(Group.WORLD, "Island random-tick screening", "the island owner checks every chunk"),
        RANDOM_TICK_LIST(Group.WORLD, "Incremental random-tick list", "Main must collect and partition the chunk list"),
        SLEEPING_TICKERS(Group.WORLD, "Sleeping block-entity skip", "the block-entity pass walks sleeping tickers"),
        PLAYER_TICKS(Group.PLAYERS, "Island player ticks", "the server thread owns player ticks"),
        PACKETS(Group.PLAYERS, "Island packet handling", "packets are handled on the server thread"),
        CONNECTION_OUTBOX(Group.PLAYERS, "Batched network sends", "the event loop wakes for each send"),
        CHUNK_DELIVERY(Group.PLAYERS, "Shared chunk delivery", "Main builds chunk packets for each player"),
        CHUNK_BRIDGE(Group.OTHER, "Chunk access bridge", "off-thread chunk reads use vanilla's main-thread handoff"),
        C2ME_PROBES(Group.OTHER, "C2ME holder probes", "regional reads use the regular holder lookup"),
        LITHIUM(Group.OTHER, "Lithium companion coverage", "some Lithium-specific paths are unavailable"),
        FASTUTIL(Group.OTHER, "Fastutil synchronization", "some collections keep their original methods"),
        ORDER_IDS(Group.OTHER, "Item order IDs", "items keep their native IDs"),
        FABROLIA(Group.OTHER, "Fabrolia", "Fabrolia is disabled");

        public final Group group;
        public final String title;
        private final OptimizationStatus status;

        Feature(Group group, String title, String cost) {
            this.group = group;
            this.title = title;
            status = new OptimizationStatus(System::nanoTime,
                    (delay, action) -> CompletableFuture.delayedExecutor(delay, TimeUnit.NANOSECONDS, Runnable::run)
                            .execute(action),
                    view -> {
                        if (view.state() == OptimizationStatus.State.SUSPENDED) {
                            LOGGER.warn("{} suspended: {}; {}{}", title, view.reason(), cost,
                                    view.restart() ? " (restart required)" : "");
                        } else {
                            LOGGER.info("{} is running again", title);
                        }
                    });
        }

        public OptimizationStatus.View view() {
            if (this == SLEEPING_TICKERS && started && PlatformUtils.isModLoaded("lithium")) {
                if (!LithiumBlockEntityTickTime.sleepingTickerSkipAvailable()) {
                    status.offForMode("the composed block-entity ticker cannot be verified");
                } else {
                    update(!FabroliaConfig.disabled, Feature.ASYNC.status.view().state() == OptimizationStatus.State.ON
                            ? null : ISLANDS_NOT_RUNNING);
                }
            }
            return status.view();
        }

        private void update(boolean configured, String blocker) {
            status.update(configured, blocker, false);
        }
    }

    public static void start() {
        spawnMixins = SpawnProbe.mixinBlocker();
        spawnListeners = PlatformUtils.hooksSpawnAttempts();
        if (c2meProbeBlocker == null && PlatformUtils.isModLoaded("c2me-rewrites-chunk-system")
                && !C2meRegionalHolderCompatibility.readable()) {
            c2meProbeBlocker = "another mod changed the holder lookup of C2ME (c2me-rewrites-chunk-system)";
        }
        started = true;
        refresh();
    }

    /** Startup and successful lifecycle/configuration changes, never a per-unit eligibility check. */
    public static void refresh() {
        if (!started) return;
        boolean enabled = !FabroliaConfig.disabled;
        boolean regions = enabled && RegionScheduler.isActive();
        boolean async = regions && FabroliaConfig.regionEventScheduler && !FabroliaConfig.asyncFailClosedTripped;
        boolean playerTicks = async && RegionalPlayerEntityTicksV2.enabled();
        String asyncBlocker = !regions ? REGIONS_NOT_RUNNING : FabroliaConfig.asyncFailClosedTripped
                ? "an unsafe cross-island write tripped the compatibility latch" : null;
        String helpers = !async ? ISLANDS_NOT_RUNNING : !FabroliaConfig.islandEntityParallel
                ? "island entity calculations are off" : RegionScheduler.workerCount() < 2
                ? "only one region worker is configured" : null;

        Feature.FABROLIA.update(enabled, null);
        Feature.REGIONS.update(enabled && FabroliaConfig.enableRegionThreading, regions ? null : REGIONS_NOT_RUNNING);
        Feature.ASYNC.status.update(enabled && FabroliaConfig.regionEventScheduler,
                asyncBlocker, regions && FabroliaConfig.asyncFailClosedTripped);
        Feature.CROSS_DIMENSION.update(enabled && FabroliaConfig.fabroliaCrossDimCoupling,
                async ? null : ISLANDS_NOT_RUNNING);
        Feature.ENTITY_CALCULATIONS.update(enabled && FabroliaConfig.islandEntityParallel, helpers);
        boolean crowdConfigured = FabroliaConfig.islandCrowdParallel;
        boolean crowdRestart = enabled && crowdConfigured != CrowdRandom.ENABLED;
        String crowdPending = crowdConfigured ? "not installed at startup" : "still runs until restart";
        Feature.PARALLEL_MOBS.status.update(enabled && crowdConfigured,
                crowdRestart ? crowdPending : !async ? ISLANDS_NOT_RUNNING : null, crowdRestart);
        boolean randomConfigured = enabled && FabroliaConfig.islandEntityParallel;
        Feature.RANDOM_TICK_HELP.status.update(randomConfigured && crowdConfigured,
                crowdRestart && randomConfigured ? crowdPending : helpers, crowdRestart && randomConfigured);
        Feature.SPAWN.update(enabled && FabroliaConfig.enableFabroliaSpawn,
                ParallelProcessor.executor == null ? "the helper pool is unavailable" : null);
        updateSpawnHelp(helpers);
        Feature.SPAWN_RESERVATION.update(enabled && FabroliaConfig.fabroliaSpawnLocalCapReservation,
                async || FabroliaConfig.enableFabroliaSpawn ? null : "Fabrolia spawning is off");
        if (regions) {
            Feature.FLAT_DESPAWN.status.offForMode("not used with region threading");
        } else {
            Feature.FLAT_DESPAWN.update(enabled && FabroliaConfig.enableFabroliaDespawn, null);
        }
        if (PlatformUtils.isModLoaded("vmp")) {
            Feature.TRACKING.update(enabled && FabroliaConfig.enableFabroliaVmpTracking,
                    ParallelProcessor.executor == null ? "the helper pool is unavailable" : null);
            Feature.VMP_PAIRING.status.update(enabled, vmpPairingBlocker, vmpPairingBlocker != null);
        }
        Feature.RANDOM_TICKS.update(enabled && FabroliaConfig.enableFabroliaRandomTicks,
                regions ? null : REGIONS_NOT_RUNNING);
        updateRandomTickList();
        Feature.PLAYER_TICKS.update(enabled && FabroliaConfig.enablePlayerTickActor, playerTicks ? null
                : !async ? ISLANDS_NOT_RUNNING : "the player-tick runtime gate was refused");
        Feature.PACKETS.update(enabled && FabroliaConfig.enablePlayerTickActor,
                playerTicks ? null : "island player ticks are not running");
        Feature.CHUNK_DELIVERY.status.update(true, chunkBatchBlocker, chunkBatchBlocker != null);
        Feature.CONNECTION_OUTBOX.update(true, null);
        Feature.CHUNK_BRIDGE.update(true, null);
        if (PlatformUtils.isModLoaded("c2me-rewrites-chunk-system")) {
            Feature.C2ME_PROBES.status.update(enabled && FabroliaConfig.islandEntityParallel,
                    c2meProbeBlocker != null ? c2meProbeBlocker : helpers, c2meProbeBlocker != null);
        }
        if (PlatformUtils.isModLoaded("lithium")) {
            Feature.LITHIUM.status.update(enabled, lithiumBlocker, lithiumBlocker != null);
        }
        if (PlatformUtils.isModLoaded("fabricloader")) {
            Feature.FASTUTIL.status.update(enabled, fastutilBlocker, fastutilBlocker != null);
        }
        Feature.ORDER_IDS.update(enabled && OrderIds.ENABLED, async ? null : ISLANDS_NOT_RUNNING);
    }

    /** The settings commands also record who made an explicit change. */
    public static void changedBy(Feature feature, boolean enabled, String actor) {
        LOGGER.info("{} switched {} {}", actor, feature.title, enabled ? "on" : "off");
        refresh();
    }

    public static void spawnListeners(boolean present) {
        if (spawnListeners == present) return;
        spawnListeners = present;
        if (started) refresh();
    }

    private static void updateSpawnHelp(String helpers) {
        String blocker = spawnMixins != null ? spawnMixins : spawnListeners ? SPAWN_LISTENERS : helpers;
        Feature.SPAWN_HELP.status.update(!FabroliaConfig.disabled && FabroliaConfig.islandEntityParallel,
                blocker, spawnMixins != null);
    }

    public static void chunkBatches(String blocker) {
        chunkBatchBlocker = blocker;
        if (started) Feature.CHUNK_DELIVERY.status.update(true, blocker, true);
    }

    public static void serverCoreRandomTickList(boolean affectsDistance, boolean unknown) {
        String blocker = unknown ? SERVERCORE_UNKNOWN : affectsDistance ? SERVERCORE_DISTANCE : null;
        if (randomTickListBlocker == blocker) return;
        randomTickListBlocker = blocker;
        if (started) updateRandomTickList();
    }

    private static void updateRandomTickList() {
        Feature.RANDOM_TICK_LIST.update(!FabroliaConfig.disabled && FabroliaConfig.enableFabroliaRandomTicks,
                !RegionScheduler.isActive() ? REGIONS_NOT_RUNNING : randomTickListBlocker);
    }

    public static void mixinUnavailable(Feature feature, String reason) {
        switch (feature) {
            case LITHIUM -> { if (lithiumBlocker == null) lithiumBlocker = reason; }
            case C2ME_PROBES -> c2meProbeBlocker = reason;
            case VMP_PAIRING -> vmpPairingBlocker = reason;
            case FASTUTIL -> { if (fastutilBlocker == null) fastutilBlocker = reason; }
            default -> throw new IllegalArgumentException(feature.name());
        }
        if (started) refresh();
    }
}
