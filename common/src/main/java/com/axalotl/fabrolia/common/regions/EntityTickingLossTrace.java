package com.axalotl.fabrolia.common.regions;

import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.server.level.ChunkLevel;

import java.util.function.LongConsumer;
import java.util.function.LongToIntFunction;

/**
 * Completed-wave filter for chunks leaving {@code ENTITY_TICKING}.
 *
 * <p>{@code SimulationChunkTracker.setLevel} observes transient non-entity-ticking states while a
 * level-increase wave lifts and relaxes nodes. Each crossing records a candidate; {@link #judge}
 * compares the previous completed wave against the relaxed result. Caller-serialized (chunk-map monitor).
 */
public final class EntityTickingLossTrace {
    private final LongOpenHashSet candidates = new LongOpenHashSet();

    /** {@code setLevel} HEAD: the level of {@code pos} goes {@code from -> to}. */
    public void noteLevelChange(long pos, int from, int to) {
        if (ChunkLevel.isEntityTicking(from) && !ChunkLevel.isEntityTicking(to)) {
            candidates.add(pos);
        }
    }

    public boolean isEmpty() {
        return candidates.isEmpty();
    }

    /**
     * Wave end: reports every candidate that was entity-ticking in the previous
     * completed wave and is not entity-ticking now, then forgets all candidates.
     */
    public void judge(LongToIntFunction previousCompleted, LongToIntFunction current,
                      LongConsumer lost) {
        if (candidates.isEmpty()) return;
        try {
            LongIterator it = candidates.iterator();
            while (it.hasNext()) {
                long pos = it.nextLong();
                if (ChunkLevel.isEntityTicking(previousCompleted.applyAsInt(pos))
                        && !ChunkLevel.isEntityTicking(current.applyAsInt(pos))) {
                    lost.accept(pos);
                }
            }
        } finally {
            candidates.clear();
        }
    }

    public void clear() {
        candidates.clear();
    }
}
