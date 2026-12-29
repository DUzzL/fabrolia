package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.parallelised.utils.FabroliaRandomStriping;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.LegacyRandomSource;

/** A root visit, including its passengers, draws by list rank rather than carrier assignment. */
public final class CrowdRandom {
    /** The installed mixin, not a value that can change after /reload, determines the active mode. */
    public static final boolean ENABLED = SoundSource.class.isAssignableFrom(net.minecraft.world.level.Level.class);

    public interface SoundSource {
        RandomSource fabrolia$soundSeeds();
    }

    record Phase(RandomSource level, RandomSource sounds, long levelSeed, long soundSeed) {
        void advance(long counts) {
            if (counts == 0) return;
            int world = (int) (counts >>> 32);
            if (world != 0) level.consumeCount(world);
            if ((int) counts != 0) sounds.consumeCount((int) counts);
        }
    }

    static long seed(long world, int dimension, long gameTime, int firstId) {
        long identity = FabroliaRandomStriping.mix64(world ^ Integer.toUnsignedLong(dimension));
        return FabroliaRandomStriping.mix64(FabroliaRandomStriping.mix64(identity + gameTime) ^ firstId);
    }

    static Phase begin(ServerLevel level, int firstId) {
        RandomSource world = level.getRandom();
        RandomSource sounds = ((SoundSource) level).fabrolia$soundSeeds();
        // Distinct island cuts can start in the same dimension and game tick.
        long key = seed(level.getSeed(), level.dimension().identifier().hashCode(), level.getGameTime(), firstId);
        return new Phase(world, sounds, key, FabroliaRandomStriping.mix64(~key));
    }

    /** Count primitive LCG steps, including rejection sampling and Gaussian pairs. */
    private static final class Draws extends LegacyRandomSource {
        int count;

        Draws() { super(0L); }

        @Override public int next(int bits) {
            count++;
            return super.next(bits);
        }
    }

    private final Draws world = new Draws();
    private final Draws sounds = new Draws();
    private Phase phase;
    private long offset;
    private boolean firstWorld, firstSound;

    void enter(Phase phase, int rank) {
        if (this.phase != null) throw new IllegalStateException("Nested island entity visit");
        this.phase = phase;
        offset = 0x9e3779b97f4a7c15L * (rank + 1L);
        firstWorld = firstSound = true;
    }

    long leave() {
        phase = null;
        long counts = (long) world.count << 32 | Integer.toUnsignedLong(sounds.count);
        world.count = sounds.count = 0;
        return counts;
    }

    public static LegacyRandomSource world(Object source) {
        if (!(Thread.currentThread() instanceof RegionWorkerThread worker)) return null;
        CrowdRandom visit = worker.crowdRandom;
        if (visit == null || visit.phase == null || visit.phase.level != source) return null;
        if (visit.firstWorld) {
            visit.world.setSeed(FabroliaRandomStriping.mix64(visit.phase.levelSeed + visit.offset));
            visit.firstWorld = false;
        }
        return visit.world;
    }

    public static RandomSource sounds(RandomSource source) {
        if (!(Thread.currentThread() instanceof RegionWorkerThread worker)) return source;
        CrowdRandom visit = worker.crowdRandom;
        if (visit == null || visit.phase == null || visit.phase.sounds != source) return source;
        if (visit.firstSound) {
            visit.sounds.setSeed(FabroliaRandomStriping.mix64(visit.phase.soundSeed + visit.offset));
            visit.firstSound = false;
        }
        return visit.sounds;
    }
}
