package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.parallelised.utils.FabroliaRandomStriping;
import com.axalotl.fabrolia.common.platform.PlatformUtils;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Util;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.entity.SpawnPlacements;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.chunk.LevelChunk;
import org.jetbrains.annotations.Nullable;

import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.LongAdder;

/** Read through the last check before construction. Only the owner constructs mobs and spends caps. */
public final class SpawnProbe {
    private static final int PART = 32;
    private static final LongAdder SCREENED = new LongAdder();
    private static final LongAdder REPLAYED = new LongAdder();
    private final ServerLevel level;
    private final FabroliaRandomStriping.SharedWorldSource random;
    private final NaturalSpawner.SpawnState state;
    private final List<LevelChunk> chunks;
    private final List<MobCategory> categories;
    private final long seed;
    private final CrowdRandom.Phase streams;
    /** Before screening: categories allowed by the census. After: those needing live validation. */
    private final int[] open;

    private SpawnProbe(ServerLevel level, FabroliaRandomStriping.SharedWorldSource random, NaturalSpawner.SpawnState state,
                       List<LevelChunk> chunks, LongSet gate, List<MobCategory> categories, CrowdRandom.Phase streams) {
        this.level = level;
        this.random = random;
        this.state = state;
        this.chunks = chunks;
        this.categories = categories;
        this.streams = streams;
        seed = streams == null ? level.getRandom().nextLong() : streams.levelSeed();
        open = new int[chunks.size()];
        for (int i = 0; i < open.length; i++) {
            var pos = chunks.get(i).getPos();
            if (!gate.contains(pos.pack())) continue;
            for (int c = 0; c < categories.size(); c++) {
                if (state.canSpawnForCategoryLocal(categories.get(c), pos)) open[i] |= 1 << c;
            }
        }
    }

    public static void shuffle(ServerLevel level, List<LevelChunk> chunks) {
        if (!CrowdRandom.ENABLED) {
            Util.shuffle(chunks, level.getRandom());
        } else if (chunks.size() > 1) {
            shuffle(chunks, CrowdRandom.seed(level.getSeed(), level.dimension().identifier().hashCode(),
                    level.getGameTime(), 0x53485546));
        }
    }

    static void shuffle(List<LevelChunk> chunks, long seed) {
        // An edge holder can enter the cut before it can spawn. A length-dependent shuffle would
        // reorder two unrelated successful packs and give their mobs different entity IDs.
        chunks.sort(Comparator.comparingLong(c -> FabroliaRandomStriping.mix64(seed ^ c.getPos().pack())));
    }

    public static @Nullable SpawnProbe run(ServerLevel level, List<LevelChunk> chunks, @Nullable LongSet gate,
                                           NaturalSpawner.SpawnState state, List<MobCategory> categories) {
        if (gate == null || gate.isEmpty() || categories.size() > Integer.SIZE
                || !(Thread.currentThread() instanceof RegionWorkerThread worker)) return null;
        boolean ranked = CrowdRandom.ENABLED;
        var random = level.getRandom() instanceof FabroliaRandomStriping.SharedWorldSource source ? source : null;
        if (!ranked && (gate.size() < 4 * PART || !worker.allowsParallelCalculations()
                || random == null || !random.fabrolia$striped())) return null;
        boolean readOnly = Hooks.BLOCKER == null && !PlatformUtils.hooksSpawnAttempts();
        if (!readOnly && !ranked) return null;
        var streams = ranked ? CrowdRandom.begin(level, 0x53504157) : null;
        SpawnProbe probe = new SpawnProbe(level, random, state, chunks, gate, categories, streams);
        if (readOnly) {
            if (worker.tryReadInParts(chunks.size(), ranked ? 12 : PART, probe::probe)) return probe;
            // Even with one worker, decide misses before the first live insertion.
            if (ranked) probe.probe(0, chunks.size());
        }
        return ranked ? probe : null;
    }

    private void probe(int from, int to) {
        boolean[] hit = new boolean[1];
        NaturalSpawner.SpawnPredicate last = (type, in, pos, chunk) -> {
            hit[0] = true;
            return false;
        };
        long own = streams == null ? random.fabrolia$swapStream(0L) : 0;
        int checked = 0;
        try {
            for (int i = from; i < to; i++) {
                for (int left = open[i]; left != 0; left &= left - 1) {
                    int c = Integer.numberOfTrailingZeros(left);
                    hit[0] = false;
                    CrowdRandom visit = enter(i, c);
                    try {
                        NaturalSpawner.spawnCategoryForChunk(categories.get(c), level, chunks.get(i), last, (mob, chunk) -> {});
                    } finally {
                        if (visit != null) visit.leave();
                    }
                    checked++;
                    if (!hit[0]) open[i] &= ~(1 << c);
                }
            }
        } finally {
            if (streams == null) random.fabrolia$swapStream(own);
        }
        SCREENED.add(checked);
    }

    /** Vanilla repeats the distance, placement, pack and cost checks against the live world in shuffle order. */
    public void spawn(int i) {
        for (int left = open[i]; left != 0; left &= left - 1) {
            int c = Integer.numberOfTrailingZeros(left);
            long own = streams == null ? random.fabrolia$swapStream(0L) : 0;
            CrowdRandom visit = enter(i, c);
            try {
                NaturalSpawner.spawnForChunk(level, chunks.get(i), state, List.of(categories.get(c)));
                REPLAYED.increment();
            } finally {
                if (visit != null) visit.leave();
                else random.fabrolia$swapStream(own);
            }
        }
    }

    private CrowdRandom enter(int i, int c) {
        if (streams != null) {
            long key = chunks.get(i).getPos().pack();
            long position = FabroliaRandomStriping.mix64(key + categories.get(c).ordinal() * 0x9e3779b97f4a7c15L);
            return ((RegionWorkerThread) Thread.currentThread()).enterVisit(streams, (int) position);
        }
        random.fabrolia$swapStream(FabroliaRandomStriping.mix64(seed + i * (long) Integer.SIZE + c));
        return null;
    }

    public static long screened() { return SCREENED.sum(); }
    public static long replayed() { return REPLAYED.sum(); }

    public static @Nullable String mixinBlocker() {
        return Hooks.BLOCKER;
    }

    /** Mixins of other mods in the attempt may write, count, or draw random numbers of their own. */
    private static final class Hooks {
        static final String BLOCKER = scan();

        private static @Nullable String scan() {
            Set<String> owners = new TreeSet<>();
            for (Class<?> target : List.of(NaturalSpawner.class, NaturalSpawner.SpawnState.class, SpawnPlacements.class)) {
                for (var method : target.getDeclaredMethods()) {
                    String name = AppliedMixinHooks.mixin(method);
                    // These change category selection and counts, not the attempt.
                    if (name == null || name.startsWith("com.axalotl.fabrolia.")
                            || name.startsWith("me.wesley1808.servercore.mixin.features.mob_spawning.")
                            || name.startsWith("com.ishland.c2me.notickvd.")
                            || name.startsWith("net.caffeinemc.mods.lithium.")) continue;
                    owners.add(AppliedMixinHooks.owner(name));
                }
            }
            return owners.isEmpty() ? null : "natural spawning has hooks from " + String.join(", ", owners);
        }
    }
}
