package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.parallelised.utils.FabroliaRandomStriping;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.concurrent.atomic.LongAdder;

/** Screen quiet chunks with vanilla's own draw loop, including Lithium's sparse-section sampler. */
public final class RandomChunkPass {
    /** A mod runs a callback in the selection loop itself. */
    public interface OrderedOnly {}

    private static final LongAdder SCREENED = new LongAdder();
    private static final LongAdder REPLAYED = new LongAdder();
    private static final Comparator<LevelChunk> CHUNK_ORDER = Comparator.comparingLong(chunk -> chunk.getPos().pack());
    private final ArrayList<LevelChunk> chunks;
    private final ServerLevel level;
    private final int speed;
    private final CrowdRandom.Phase streams;
    private long[] quiet;

    public RandomChunkPass(ServerLevel level, int speed) {
        this(level, speed, CrowdRandom.ENABLED ? CrowdRandom.begin(level, 0x52414e44) : null);
    }

    RandomChunkPass(ServerLevel level, int speed, CrowdRandom.Phase streams) {
        this.level = level;
        this.speed = speed;
        this.streams = streams;
        chunks = streams == null ? null : new ArrayList<>();
    }

    public void accept(LevelChunk chunk) {
        if (chunks == null) {
            RegionScheduler.runSuccessBodyIfHealthy(() -> level.tickChunk(chunk, speed));
        } else {
            chunks.add(chunk);
        }
    }

    public void finish() {
        if (chunks == null || chunks.isEmpty()) return;
        int size = chunks.size();
        // Rebuilt cells can have a different hash-table order. Loot draws and updates follow the chunk, never that order.
        chunks.sort(CHUNK_ORDER);
        RegionWorkerThread owner = (RegionWorkerThread) Thread.currentThread();
        boolean shared = false;
        if (!(level instanceof OrderedOnly) && speed > 0 && size >= 96 && owner.allowsParallelCalculations()) {
            quiet = new long[size];
            shared = owner.tryReadInParts(size, 24, this::screen);
        }
        if (shared) SCREENED.add(size);
        int replayed = 0;
        for (int i = 0; i < size; i++) {
            LevelChunk chunk = chunks.get(i);
            // A previous tick can have spread into a formerly quiet chunk, even across several sections.
            if (shared && quiet[i] == ((FabroliaWriteGen) chunk).fabrolia$writeGen()) continue;
            RegionScheduler.runSuccessBodyIfHealthy(() -> draw(owner, chunk, false));
            replayed++;
        }
        if (shared) REPLAYED.add(replayed);
    }

    private void screen(int from, int to) {
        RegionWorkerThread worker = (RegionWorkerThread) Thread.currentThread();
        try {
            for (int i = from; i < to; i++) {
                LevelChunk chunk = chunks.get(i);
                worker.randomTickProbe = 1;
                draw(worker, chunk, false);
                quiet[i] = worker.randomTickProbe == 1 ? ((FabroliaWriteGen) chunk).fabrolia$writeGen() : -1;
            }
        } finally {
            worker.randomTickProbe = 0;
        }
    }

    public void thunder(LevelChunk chunk) {
        if (streams == null || !level.isThundering()) {
            level.tickThunder(chunk);
        } else {
            draw((RegionWorkerThread) Thread.currentThread(), chunk, true);
        }
    }

    private void draw(RegionWorkerThread worker, LevelChunk chunk, boolean thunder) {
        long position = chunk.getPos().pack();
        long key = FabroliaRandomStriping.mix64(streams.levelSeed() ^ position ^ (thunder ? 0xd1b54a32d192ed03L : 0L));
        int previous = worker.randomTickValue;
        CrowdRandom visit = worker.enterVisit(streams, (int) (key >>> 32));
        worker.randomTickValue = (int) key;
        try {
            if (thunder) level.tickThunder(chunk);
            else level.tickChunk(chunk, speed);
        } finally {
            worker.randomTickValue = previous;
            visit.leave();
        }
    }

    /** The worker never executes a reaction. The owner restarts this chunk with both streams at their original seeds. */
    public static boolean reacting() {
        if (!(Thread.currentThread() instanceof RegionWorkerThread worker) || worker.randomTickProbe == 0) return false;
        worker.randomTickProbe = 2;
        return true;
    }

    public static long screened() { return SCREENED.sum(); }
    public static long replayed() { return REPLAYED.sum(); }
}
