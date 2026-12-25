package com.axalotl.fabrolia.common.parallelised.utils;

import com.axalotl.fabrolia.api.spawn.FabroliaLocalCapView;
import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.config.FabroliaConfig;
import com.axalotl.fabrolia.common.mixin.server.DistanceManagerAccessor;
import com.axalotl.fabrolia.common.mixin.world.ServerLevelEntityManagerAccessor;
import com.axalotl.fabrolia.common.regions.ChunkDelivery;
import com.axalotl.fabrolia.common.regions.CompletedChunkLevels;
import com.axalotl.fabrolia.common.regions.CompletedSimulationView;
import com.axalotl.fabrolia.common.regions.FailStops;
import com.axalotl.fabrolia.common.regions.NetherPortalTransfers;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.utils.LocalCapBridge;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongList;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.SimulationChunkTracker;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LocalMobCapCalculator;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.PotentialCalculator;
import net.minecraft.world.level.biome.MobSpawnSettings;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongPredicate;

public final class ParallelSpawnHelper {

    private static final MobCategory[] CATEGORIES = MobCategory.values();
    private static final int CATEGORY_COUNT = CATEGORIES.length;

    private static boolean fabrolia$localCapLogged = false;
    private static boolean fabrolia$reservationDeclineLogged = false;
    /** The calculator can outlive its native allocation and then uses its Java shadow. */
    private record CapArena(LocalCapBridge.Arena nativeArena, FabroliaLocalCapView view) {}

    /** Close admission before detaching, then wait bounded time for readers; final reader owns deferred free. */
    private static void fabrolia$detachAndFree(CapArena a, Throwable primary) {
        a.nativeArena().close();
        Throwable failure = primary;
        try {
            a.view().fabrolia$setCapArena(null);
        } catch (Throwable cleanup) {
            failure = failure == null ? cleanup : fabrolia$mergeFailure(failure, cleanup);
        }
        try {
            long deadline = System.nanoTime() + 1_000_000L;
            while (!a.nativeArena().freeIfQuiescent()) {
                if (System.nanoTime() >= deadline) {
                    a.nativeArena().deferFree(failure);
                    break;
                }
                Thread.onSpinWait();
            }
        } catch (Throwable cleanup) {
            failure = failure == null ? cleanup : fabrolia$mergeFailure(failure, cleanup);
        }
        if (failure != null) FailStops.<RuntimeException>rethrow(failure);
    }

    /** Mandatory cleanup preserves the exact already-selected winner, never retries free. */
    private static Throwable fabrolia$freeUnpublishedArena(
            LocalCapBridge.Provider p, CapArena arena, long handle, Throwable winner) {
        try {
            if (arena != null) {
                fabrolia$detachAndFree(arena, winner);
            } else {
                p.free(handle);
            }
        } catch (Throwable cleanup) {
            fabrolia$mergeFailure(winner, cleanup);
        }
        return winner;
    }

    private static final ConcurrentHashMap<ServerLevel, CapArena> fabrolia$lastArena =
            new ConcurrentHashMap<>();

    private ParallelSpawnHelper() {}

    /** Reusable main-thread marshalling arrays for the arena's initial-mob seed. */
    private static long[] fabrolia$mobChunkBuf = new long[1024];
    private static int[] fabrolia$mobCatBuf = new int[1024];

    /**
     * Build and attach this tick's native local-cap arena via {@link LocalCapBridge} if a
     * compatible provider is registered. Returns true if the arena consumed the initial mob seed
     * (caller must then skip the Java replay).
     */
    private static boolean fabrolia$buildLocalCapArena(
            ServerLevel level, LocalMobCapCalculator localMobCap,
            Long2ObjectOpenHashMap<int[]> weightedSeed, int weightedCount) {
        if (level == null || localMobCap == null) {
            RegionScheduler.commitSuccessIfHealthy(() -> {});
            return false;
        }
        LocalCapBridge.Provider[] provider = new LocalCapBridge.Provider[1];
        RegionScheduler.runSuccessBodyIfHealthy(
                () -> provider[0] = LocalCapBridge.provider());
        LocalCapBridge.Provider p = provider[0];
        RegionScheduler.runSuccessBodyIfHealthy(() -> {
            CapArena prev = fabrolia$lastArena.remove(level);
            if (prev != null) {
                fabrolia$detachAndFree(prev, null);
            }
        });
        if (p == null) {
            RegionScheduler.commitSuccessIfHealthy(() -> {});
            return false;
        }
        // Decline providers without pack reservation when reservation is enabled.
        boolean reservationDeclined = RegionScheduler.callSuccessBooleanIfHealthy(
                () -> FabroliaConfig.fabroliaSpawnLocalCapReservation
                        && !p.supportsPackReservation());
        if (reservationDeclined) {
            RegionScheduler.runSuccessBodyIfHealthy(() -> {
                if (!fabrolia$reservationDeclineLogged) {
                    fabrolia$reservationDeclineLogged = true;
                    FabroliaConfig.LOGGER.info("[Fabrolia] Local mob-cap arena DECLINED — provider lacks "
                            + "pack-reservation support; using the Java local-cap path (vanilla-equivalent). "
                            + "Update the provider or /fabrolia regions localcapreserve off to re-enable the arena.");
                }
            });
            RegionScheduler.commitSuccessIfHealthy(() -> {});
            return false;
        }
        int[] count = new int[1];
        long[][] chunkBuffer = new long[1][];
        int[][] categoryBuffer = new int[1][];
        RegionScheduler.runSuccessBodyIfHealthy(() -> {
            int n = weightedCount;
            if (n < 0) {
                throw new IllegalStateException("negative local-cap seed count " + n);
            }
            long[] chunks = fabrolia$mobChunkBuf;
            int[] cats = fabrolia$mobCatBuf;
            if (chunks.length < n) {
                int cap = Math.max(n, chunks.length * 2);
                fabrolia$mobChunkBuf = chunks = new long[cap];
                fabrolia$mobCatBuf = cats = new int[cap];
            }
            count[0] = n;
            chunkBuffer[0] = chunks;
            categoryBuffer[0] = cats;
        });
        int n = count[0];
        long[] chunks = chunkBuffer[0];
        int[] cats = categoryBuffer[0];
        int[] written = new int[1];
        for (var it = weightedSeed.long2ObjectEntrySet().fastIterator(); it.hasNext(); ) {
            var entry = it.next();
            // One occupied chunk is one atomic pure-marshalling body. A peer
            // W either precedes this chunk or observes the complete chunk;
            // no native/provider state exists until all chunks validate.
            RegionScheduler.runSuccessBodyIfHealthy(() -> {
                long chunkKey = entry.getLongKey();
                int[] mobs = entry.getValue();
                if (mobs == null || mobs.length < CATEGORY_COUNT) {
                    throw new IllegalStateException(
                            "invalid weighted local-cap vector for chunk " + chunkKey);
                }
                int cursor = written[0];
                for (int category = 0; category < CATEGORY_COUNT; category++) {
                    int copies = mobs[category];
                    if (copies < 0 || copies > n - cursor) {
                        throw new IllegalStateException(
                                "invalid weighted local-cap count " + copies
                                        + " for chunk " + chunkKey
                                        + " category " + category);
                    }
                    int end = cursor + copies;
                    Arrays.fill(chunks, cursor, end, chunkKey);
                    Arrays.fill(cats, cursor, end, category);
                    cursor = end;
                }
                written[0] = cursor;
            });
        }
        RegionScheduler.runSuccessBodyIfHealthy(() -> {
            if (written[0] != n) {
                throw new IllegalStateException(
                        "weighted local-cap seed mismatch " + written[0] + "/" + n);
            }
        });

        FabroliaLocalCapView[] viewSlot = new FabroliaLocalCapView[1];
        RegionScheduler.runSuccessBodyIfHealthy(
                () -> viewSlot[0] = (FabroliaLocalCapView) (Object) localMobCap);
        FabroliaLocalCapView view = viewSlot[0];
        long[] builtHandle = new long[1];
        CapArena[] ownership = new CapArena[1];
        boolean[] ownershipPublished = new boolean[1];
        try {
            // Native construction is one exact body; builtHandle retains an unowned allocation for cleanup.
            RegionScheduler.runSuccessBodyIfHealthy(() -> {
                builtHandle[0] = p.buildArena(level, chunks, cats, n);
                if (builtHandle[0] != 0L) {
                    ownership[0] = new CapArena(new LocalCapBridge.Arena(p, builtHandle[0]), view);
                }
            });
            long h = builtHandle[0];
            if (h == 0L) {
                RegionScheduler.commitSuccessIfHealthy(() -> {});
                return false;
            }

            CapArena arena = ownership[0];
            RegionScheduler.runSuccessBodyIfHealthy(() -> {
                view.fabrolia$setCapArena(arena.nativeArena());
                CapArena existing = fabrolia$lastArena.putIfAbsent(level, arena);
                if (existing != null) {
                    throw new IllegalStateException(
                            "native local-cap arena already owned for level");
                }
                ownershipPublished[0] = true;
            });
        } catch (Throwable winner) {
            long h = builtHandle[0];
            CapArena arena = ownership[0];
            boolean published = ownershipPublished[0]
                    || arena != null && fabrolia$lastArena.get(level) == arena;
            if (h != 0L && !published) {
                winner = fabrolia$freeUnpublishedArena(p, arena, h, winner);
            }
            FailStops.<RuntimeException>rethrow(winner);
        }
        // Shadow-seed Java maps before publishing SpawnState so lastSpawnState readers after arena detach see
        // seed-exact counts.
        long[][] seedChunkSlot = new long[1][];
        int[][] seedCategorySlot = new int[1][];
        RegionScheduler.runSuccessBodyIfHealthy(() -> {
            seedChunkSlot[0] = Arrays.copyOf(chunks, n);
            seedCategorySlot[0] = Arrays.copyOf(cats, n);
        });
        long[] seedChunks = seedChunkSlot[0];
        int[] seedCats = seedCategorySlot[0];
        RegionScheduler.runSuccessBodyIfHealthy(
                () -> view.fabrolia$seedJavaShadow(
                        seedChunks, seedCats, seedChunks.length));
        RegionScheduler.runSuccessBodyIfHealthy(() -> {
            if (!fabrolia$localCapLogged) {
                fabrolia$localCapLogged = true;
                FabroliaConfig.LOGGER.info("[Fabrolia] Local mob-cap arena ACTIVE (provider) — handle built, {} initial mobs seeded natively (+Java shadow)", n);
            }
        });
        RegionScheduler.commitSuccessIfHealthy(() -> {});
        return true;
    }

    /** Retire the level's arena; outstanding leases own deferred final-reader cleanup. */
    public static void fabrolia$freeLocalCapHandle(ServerLevel level) {
        CapArena prev = fabrolia$lastArena.get(level);
        if (prev != null) {
            if (!fabrolia$lastArena.remove(level, prev)) {
                throw new IllegalStateException("native local-cap arena ownership changed during teardown");
            }
            fabrolia$detachAndFree(prev, null);
        }
    }

    public record ChargeEntry(BlockPos pos, double charge) {}

    /** Release all per-level registries and off-heap arena state on level unload. */
    public static void onLevelUnload(ServerLevel level) {
        SpawnCensus.clearLevel(level);
        SpawnIndex.clearLevel(level);
        ((FabroliaThreadNeighborUpdaters) level).fabrolia$releaseThreadNeighborUpdaters();
        PlayerChunkIndex.onLevelUnload(level);
        fabrolia$freeLocalCapHandle(level);
        ChunkDelivery.dropLevelCache(level);
        NetherPortalTransfers.onLevelUnload(level);
    }

    /**
     * Incremental-census {@code NaturalSpawner.createState}. Evaluates chunk spawnability and
     * frozen-corpse filtering live; skips potential charges and native arena when no category is
     * spawnable (still seeding the Java local-cap maps for {@code lastSpawnState} readers).
     */
    public static NaturalSpawner.SpawnState buildState(int spawnableChunkCount, ServerLevel level,
            NaturalSpawner.ChunkGetter fullChunks, LocalMobCapCalculator localMobCap) {
        RegionScheduler.throwWorkerFailureIfAny();
        NaturalSpawner.ChunkGetter chunkGetter = censusChunks(simulationLevels(level), fullChunks);
        boolean auditTick = RegionScheduler.callSuccessBooleanIfHealthy(
                () -> (level.getGameTime() & 255) == 0);
        if (auditTick) {
            fabrolia$auditFailStop(level);
        }
        SpawnCensus.Reduced[] reducedSlot = new SpawnCensus.Reduced[1];
        RegionScheduler.runSuccessBodyIfHealthy(
                () -> reducedSlot[0] = SpawnCensus.reduce(level, chunkGetter));
        SpawnCensus.Reduced red = reducedSlot[0];
        NaturalSpawner.SpawnState[] probeSlot = new NaturalSpawner.SpawnState[1];
        RegionScheduler.runSuccessBodyIfHealthy(() ->
                probeSlot[0] = new NaturalSpawner.SpawnState(
                        spawnableChunkCount, red.counts(),
                        new PotentialCalculator(), localMobCap));
        NaturalSpawner.SpawnState probe = probeSlot[0];
        @SuppressWarnings("unchecked")
        List<MobCategory>[] spawnableSlot = new List[1];
        RegionScheduler.runSuccessBodyIfHealthy(() ->
                spawnableSlot[0] = NaturalSpawner.getFilteredSpawningCategories(
                        probe, true, true));
        List<MobCategory> spawnable = spawnableSlot[0];
        if (spawnable.isEmpty()) {
            fabrolia$seedJavaCountWeighted(localMobCap, red.mobSeed());
            return probe;
        }
        PotentialCalculator potential = fabrolia$potentialCharges(level, chunkGetter, null);
        boolean arenaSeeded = RegionScheduler.callSuccessBooleanIfHealthy(
                () -> fabrolia$buildLocalCapArena(
                        level, localMobCap, red.mobSeed(), red.totalMobs()));
        if (!arenaSeeded) {
            fabrolia$seedJavaCountWeighted(localMobCap, red.mobSeed());
        }
        NaturalSpawner.SpawnState[] result = new NaturalSpawner.SpawnState[1];
        RegionScheduler.runSuccessBodyIfHealthy(() ->
                result[0] = new NaturalSpawner.SpawnState(
                        spawnableChunkCount, red.counts(), potential, localMobCap));
        return result[0];
    }

    private static CompletedChunkLevels simulationLevels(ServerLevel level) {
        DistanceManager distances = level.getChunkSource().chunkMap.getDistanceManager();
        return ((CompletedSimulationView) ((DistanceManagerAccessor) distances).fabrolia$simulationChunkTracker())
                .fabrolia$completedLevels();
    }

    /** Exclude chunks outside C2ME's simulation distance (defaultLevel > MAX_LEVEL) from the census. */
    static NaturalSpawner.ChunkGetter censusChunks(CompletedChunkLevels levels,
                                                   NaturalSpawner.ChunkGetter fullChunks) {
        if (levels.defaultLevel() <= SimulationChunkTracker.MAX_LEVEL) return fullChunks;
        return (key, output) -> {
            if (levels.holds(key)) fullChunks.query(key, output);
        };
    }

    /** Evaluate potential charges for cost-bearing entities in chunks admitted by {@code chunkGetter}. */
    private static PotentialCalculator fabrolia$potentialCharges(
            ServerLevel level, NaturalSpawner.ChunkGetter chunkGetter,
            LongPredicate laneKeys) {
        PotentialCalculator[] potentialSlot = new PotentialCalculator[1];
        RegionScheduler.runSuccessBodyIfHealthy(
                () -> potentialSlot[0] = new PotentialCalculator());
        PotentialCalculator potential = potentialSlot[0];
        for (Entity e : SpawnCensus.census(level).costBearing) {
            if (laneKeys != null && !laneKeys.test(ChunkPos.pack(e.blockPosition()))) continue;
            ChargeEntry[] chargeSlot = new ChargeEntry[1];
            RegionScheduler.runSuccessBodyIfHealthy(() -> {
                if (e == null || e.isRemoved()) return;
                if (e instanceof Mob mob
                        && (mob.isPersistenceRequired()
                        || mob.requiresCustomPersistence())) return;
                if (e.getType().getCategory() == MobCategory.MISC) return;
                if (fabrolia$deadCorpse(level, e)) return;
                BlockPos pos = e.blockPosition();
                chunkGetter.query(ChunkPos.pack(pos), chunk -> {
                    MobSpawnSettings.MobSpawnCost cost = level.environmentAttributes()
                            .getValue(EnvironmentAttributes.NATURAL_MOB_SPAWNS, pos)
                            .getMobSpawnCost(e.getType());
                    if (cost != null) {
                        chargeSlot[0] = new ChargeEntry(pos, cost.charge());
                    }
                });
            });
            ChargeEntry charge = chargeSlot[0];
            if (charge != null) {
                RegionScheduler.runSuccessBodyIfHealthy(() ->
                        potential.addCharge(charge.pos(), charge.charge()));
            }
        }
        return potential;
    }

    public record LaneCensus(Object2IntOpenHashMap<MobCategory> counts,
                             PotentialCalculator potential) {}

    /** Serial island-lane census over {@code ownCells} using the plain Java local-cap calculator. */
    public static LaneCensus censusIslandLane(ServerLevel level,
                                              NaturalSpawner.ChunkGetter laneChunks,
                                              LongPredicate laneKeys,
                                              LongList ownCells, int cellShift,
                                              LocalMobCapCalculator localMobCap) {
        RegionScheduler.throwWorkerFailureIfAny();
        NaturalSpawner.ChunkGetter laneGetter = censusChunks(simulationLevels(level), laneChunks);
        SpawnCensus.Reduced[] reducedSlot = new SpawnCensus.Reduced[1];
        RegionScheduler.runSuccessBodyIfHealthy(
                () -> reducedSlot[0] = SpawnCensus.reduceSerialCells(level, laneGetter, ownCells, cellShift));
        SpawnCensus.Reduced red = reducedSlot[0];
        PotentialCalculator potential = fabrolia$potentialCharges(level, laneGetter, laneKeys);
        fabrolia$seedJavaCountWeighted(localMobCap, red.mobSeed());
        return new LaneCensus(red.counts(), potential);
    }

    private static void fabrolia$auditFailStop(ServerLevel level) {
        try {
            RegionScheduler.runSuccessBodyIfHealthy(
                    () -> SpawnCensus.audit(level));
        } catch (Throwable failure) {
            try {
                RegionScheduler.publishFatalFailure(failure);
            } catch (Throwable publicationFailure) {
                if (publicationFailure != failure) {
                    try {
                        failure.addSuppressed(publicationFailure);
                    } catch (Throwable ignored) {
                    }
                }
            }
            FailStops.<RuntimeException>rethrow(failure);
        }
    }

    public static boolean incrementalCensusActive() {
        return !FabroliaConfig.disabled && FabroliaConfig.enableFabroliaSpawn
                && ParallelProcessor.executor != null;
    }

    /** Main-only ledger audit for island lanes when Main itself uses vanilla createState. */
    public static void auditLedgerForIslandLanes(ServerLevel level) {
        fabrolia$auditFailStop(level);
    }

    private static void fabrolia$seedJavaCountWeighted(LocalMobCapCalculator calc,
            Long2ObjectOpenHashMap<int[]> mobSeed) {
        FabroliaLocalCapView view = (FabroliaLocalCapView) (Object) calc;
        for (var it = mobSeed.long2ObjectEntrySet().fastIterator(); it.hasNext(); ) {
            var entry = it.next();
            int[] mobs = entry.getValue();
            for (int cat = 0; cat < CATEGORY_COUNT; cat++) {
                if (mobs[cat] > 0) {
                    long chunkKey = entry.getLongKey();
                    int category = cat;
                    int count = mobs[cat];
                    RegionScheduler.runSuccessBodyIfHealthy(() ->
                            view.fabrolia$addMobs(chunkKey, category, count));
                }
            }
        }
    }

    /**
     * Skip dying mobs only in non-entity-ticking chunks (frozen corpses); ticking chunks still count them like vanilla.
     */
    private static boolean fabrolia$deadCorpse(ServerLevel level, Entity e) {
        if (!(e instanceof LivingEntity le) || !le.isDeadOrDying()) {
            return false;
        }
        var em = ((ServerLevelEntityManagerAccessor) level).fabrolia$entityManager();
        var ticking = ((TickingChunksAccess) em).fabrolia$tickingChunks();
        return ticking.get(e.chunkPosition().pack()) == 0;
    }

    /** Authoritative section-storage membership check (catches entities unloaded without stopTracking). */
    private static boolean fabrolia$inSections(ServerLevel level, Entity e) {
        var storage = ((TickingChunksAccess)
                ((ServerLevelEntityManagerAccessor) level).fabrolia$entityManager()).fabrolia$sectionStorage();
        var section = storage.getSection(SectionPos.asLong(e.blockPosition()));
        if (section == null) return false;
        final boolean[] found = {false};
        section.getEntities().forEach(x -> { if (x == e) found[0] = true; });
        return found[0];
    }

    /** Membership check with one settle retry for an in-flight section move. */
    static boolean fabrolia$inSectionsTolerant(ServerLevel level, Entity e) {
        if (fabrolia$inSections(level, e)) return true;
        Thread.onSpinWait();
        return fabrolia$inSections(level, e);
    }

    private static Throwable fabrolia$mergeFailure(Throwable primary, Throwable secondary) {
        if (secondary != null && secondary != primary) {
            try {
                primary.addSuppressed(secondary);
            } catch (Throwable ignored) {
                // Mandatory failure reporting cannot replace the exact first primary.
            }
        }
        return primary;
    }

    /** First-wins failure gate of one census fan-out (SpawnCensus.reduce). */
    static final class SpawnFanoutGate {
        private Throwable failure;

        void runNext(Runnable body) {
            if (body == null) throw new NullPointerException("body");
            try {
                RegionScheduler.runSuccessBodyIfHealthy(() -> {
                    synchronized (this) {
                        if (failure != null) {
                            FailStops.<RuntimeException>rethrow(failure);
                        }
                    }
                    body.run();
                });
            } catch (Throwable thrown) {
                FailStops.<RuntimeException>rethrow(publishFailure(thrown));
            }
        }

        void admitNext() {
            Throwable observed = failureOrNull();
            if (observed != null) FailStops.<RuntimeException>rethrow(observed);
            try {
                RegionScheduler.throwWorkerFailureIfAny();
            } catch (Throwable fatal) {
                FailStops.<RuntimeException>rethrow(publishFailure(fatal));
            }
            observed = failureOrNull();
            if (observed != null) FailStops.<RuntimeException>rethrow(observed);
        }

        synchronized Throwable failureOrNull() {
            return failure;
        }

        synchronized Throwable publishFailure(Throwable candidate) {
            if (candidate == null) candidate = new NullPointerException("async spawn failure");
            if (failure == null) {
                failure = candidate;
            } else if (failure != candidate) {
                fabrolia$mergeFailure(failure, candidate);
            }
            failure = RegionScheduler.publishFatalAndSelectWinner(failure);
            return failure;
        }

    }

}
