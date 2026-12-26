package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.parallelised.utils.FabroliaRandomStriping;
import com.axalotl.fabrolia.common.platform.PlatformUtils;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.entity.SpawnPlacements;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.chunk.LevelChunk;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.transformer.ClassInfo;

import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * Natural spawning of an island in two steps. Idle workers first run every attempt up to vanilla's last test before the
 * mob object exists; until there an attempt only reads. The coordinator then runs those that got that far once more, for
 * real and with the same random numbers. The others need no second look: a mob spawned meanwhile never helps them.
 */
public final class SpawnProbe {
    private static final Logger LOGGER = LoggerFactory.getLogger("Fabrolia-Spawning");
    private static final int PART = 32;

    private final ServerLevel level;
    private final FabroliaRandomStriping.SharedWorldSource random;
    private final NaturalSpawner.SpawnState state;
    private final List<LevelChunk> chunks;
    private final List<MobCategory> categories;
    private final long seed;
    /** Per chunk one bit per category: first the attempts within the local cap, after the probe those to run for real. */
    private final int[] open;

    private SpawnProbe(ServerLevel level, FabroliaRandomStriping.SharedWorldSource random, NaturalSpawner.SpawnState state,
                       List<LevelChunk> chunks, LongSet gate, List<MobCategory> categories) {
        this.level = level;
        this.random = random;
        this.state = state;
        this.chunks = chunks;
        this.categories = categories;
        seed = level.getRandom().nextLong();
        open = new int[chunks.size()];
        for (int i = 0; i < open.length; i++) {
            var pos = chunks.get(i).getPos();
            if (!gate.contains(pos.pack())) continue;
            for (int c = 0; c < categories.size(); c++) {
                if (state.canSpawnForCategoryLocal(categories.get(c), pos)) open[i] |= 1 << c;
            }
        }
    }

    /** {@code null}: too little work, no idle worker, or code of another mod in the attempt; the pass then runs as in vanilla. */
    public static @Nullable SpawnProbe run(ServerLevel level, List<LevelChunk> chunks, @Nullable LongSet gate,
                                           NaturalSpawner.SpawnState state, List<MobCategory> categories) {
        if (gate == null || gate.size() < 4 * PART || categories.size() > Integer.SIZE
                || !(Thread.currentThread() instanceof RegionWorkerThread worker) || !worker.allowsParallelCalculations()
                || !(level.getRandom() instanceof FabroliaRandomStriping.SharedWorldSource random) || !random.fabrolia$striped()
                || !Hooks.KNOWN || PlatformUtils.hooksSpawnAttempts()) return null;
        SpawnProbe probe = new SpawnProbe(level, random, state, chunks, gate, categories);
        return worker.tryReadInParts(chunks.size(), PART, probe::probe) ? probe : null;
    }

    private void probe(int from, int to) {
        boolean[] hit = new boolean[1];
        NaturalSpawner.SpawnPredicate last = (type, in, pos, chunk) -> {
            hit[0] = true;
            return false;
        };
        long own = random.fabrolia$swapStream(0L);
        try {
            for (int i = from; i < to; i++) {
                for (int left = open[i]; left != 0; left &= left - 1) {
                    int c = Integer.numberOfTrailingZeros(left);
                    hit[0] = false;
                    random.fabrolia$swapStream(stream(i, c));
                    NaturalSpawner.spawnCategoryForChunk(categories.get(c), level, chunks.get(i), last, (mob, chunk) -> {});
                    if (!hit[0]) open[i] &= ~(1 << c);
                }
            }
        } finally {
            random.fabrolia$swapStream(own);
        }
    }

    /** The coordinator, in the order of the pass. */
    public void spawn(int i) {
        for (int left = open[i]; left != 0; left &= left - 1) {
            int c = Integer.numberOfTrailingZeros(left);
            long own = random.fabrolia$swapStream(stream(i, c));
            try {
                NaturalSpawner.spawnForChunk(level, chunks.get(i), state, List.of(categories.get(c)));
            } finally {
                random.fabrolia$swapStream(own);
            }
        }
    }

    private long stream(int i, int c) {
        return FabroliaRandomStriping.mix64(seed + i * (long) Integer.SIZE + c);
    }

    /** Mixins of other mods in the attempt may write, count, or draw random numbers of their own. */
    private static final class Hooks {
        static final boolean KNOWN;

        static {
            Set<String> others = new TreeSet<>();
            for (Class<?> target : List.of(NaturalSpawner.class, NaturalSpawner.SpawnState.class, SpawnPlacements.class)) {
                for (var mixin : ClassInfo.forName(target.getName()).getAppliedMixins()) others.add(mixin.getClassName());
            }
            others.removeIf(name -> name.startsWith("com.axalotl.fabrolia.")
                    // These change which categories a pass gets and how the mobs are counted, not the attempt.
                    || name.startsWith("me.wesley1808.servercore.mixin.features.mob_spawning.")
                    || name.startsWith("com.ishland.c2me.notickvd.")
                    || name.startsWith("net.caffeinemc.mods.lithium."));
            KNOWN = others.isEmpty();
            if (!KNOWN) LOGGER.info("Natural spawning runs code of {}; idle workers cannot help with it", String.join(", ", others));
        }
    }
}
