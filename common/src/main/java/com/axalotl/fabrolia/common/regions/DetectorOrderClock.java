package com.axalotl.fabrolia.common.regions;

import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * Main publishes live inputs. An epoch uses the last inputs available before its boundary. An
 * island that reaches an epoch before Main has crossed into it reads the live input and seals
 * the epoch with it, so every detector of that epoch sees one input; Main keeps a sealed epoch.
 * Deliberate timing deviation: an input Main publishes after such a read, still before the
 * boundary, reaches the next epoch. A seal is never replaced by an earlier epoch's reader.
 */
public final class DetectorOrderClock {
    private static final int HISTORY = 8;
    private final AtomicReferenceArray<EpochSample> history = new AtomicReferenceArray<>(HISTORY);
    private volatile Live live;

    public record Sample(long dayTime, float sunAngle, int skyDarken) {}
    private record Live(long epoch, long phase, Sample sample) {}
    private record EpochSample(long epoch, Sample sample) {}

    static long epoch(long slot) {
        return Math.floorDiv(slot, 20L);
    }

    long epochAt(long slot) {
        Live current = live;
        return current == null ? -1 : epoch(slot + current.phase);
    }

    /** Is {@code slot} the one that opens its epoch, in which vanilla updates every detector? */
    boolean opensEpoch(long slot) {
        Live current = live;
        return current != null && Math.floorMod(slot + current.phase, 20L) == 0;
    }

    /**
     * Main publishes after vanilla advanced the world clock for its frame, and work Main does
     * in a frame reaches island units from the next slot on. Deliberate timing deviation: the
     * boundary is the slot after Main's frame with world time divisible by 20, one slot after
     * the wall-epoch daylight gate, so Main-started clocks keep vanilla's parity to detectors.
     */
    void publishMainFrame(long wallSlot, long frameSlot, long mainWorldTime, Sample inputs) {
        if (LandingGate.DETECTORS) {
            // Main's writes land before the island units of that tick, so the boundary is Main's
            // frame with world time divisible by 20, and islands wait for it at the landing ceiling.
            publish(wallSlot, frameSlot, mainWorldTime, inputs, Math.floorMod(mainWorldTime, 20L) == 0);
            return;
        }
        publish(wallSlot, frameSlot, mainWorldTime - 1, inputs, false);
    }

    /**
     * On Main's clock epochs count game ticks: Main publishes the inputs of game tick {@code tick}
     * before islands may run it, and an epoch takes the inputs of its first tick, the one divisible
     * by 20, as vanilla's detectors sample at game time divisible by 20.
     */
    void publishGameTick(long tick, Sample inputs) {
        publish(tick, tick, tick, inputs, Math.floorMod(tick, 20L) == 0);
    }

    /** {@code slotGameTime} is the game time of {@code frameSlot}'s tick. */
    void publish(long wallSlot, long frameSlot, long slotGameTime, Sample inputs) {
        publish(wallSlot, frameSlot, slotGameTime, inputs, false);
    }

    /** {@code boundaryFrame}: this frame's own input is the sample of the epoch it opens. */
    private void publish(long wallSlot, long frameSlot, long slotGameTime, Sample inputs, boolean boundaryFrame) {
        Live previous = live;
        // The first publication fixes the boundary to the slot whose game time is divisible by
        // 20. On a slow Main, the same cadence continues for islands that keep advancing.
        long phase = previous == null ? Math.floorMod(slotGameTime - frameSlot, 20L) : previous.phase;
        long current = epoch(wallSlot + phase);
        if (previous == null) {
            store(current, inputs);
        } else if (current > previous.epoch) {
            // Complete the elapsed boundaries with the last input actually available before
            // them. Late units still see the same input as their peers that ran on time.
            boolean own = boundaryFrame && epoch(frameSlot + phase) == current;
            for (long past = Math.max(previous.epoch + 1, current - HISTORY + 1); past <= current; past++) {
                store(past, own && past == current ? inputs : previous.sample);
            }
        }
        live = new Live(current, phase, inputs);
    }

    /** Main only. Keeps an epoch an early island sealed, and never replaces a later epoch. */
    private void store(long epoch, Sample sample) {
        int index = (int) epoch & (HISTORY - 1);
        var stored = new EpochSample(epoch, sample);
        EpochSample entry = history.get(index);
        // A failed exchange means an island sealed this index meanwhile; reread it.
        while ((entry == null || entry.epoch < epoch) && !history.compareAndSet(index, entry, stored)) {
            entry = history.get(index);
        }
    }

    /** Null only before Main's first publication, as long as there is no epoch either. */
    Sample sample(long epoch) {
        Live current = live;
        if (current == null) return null;
        int index = (int) epoch & (HISTORY - 1);
        EpochSample entry = history.get(index);
        if (entry != null && entry.epoch == epoch) return entry.sample;
        // This epoch's entry is beyond the retained history (an island that is slowed down or overloaded),
        // or a leading island sealed a later epoch at its index: a lagging reader uses the live input unsealed.
        if (epoch <= current.epoch || entry != null && entry.epoch > epoch) return current.sample;
        // Main has not crossed into this epoch: seal it with the live input. One attempt; whoever
        // won (Main's store or another island's seal) is read back, never waited for.
        if (history.compareAndSet(index, entry, new EpochSample(epoch, current.sample))) return current.sample;
        entry = history.get(index);
        return entry != null && entry.epoch == epoch ? entry.sample : current.sample;
    }

    boolean dueInUnit(long last, long epoch, long slot, long previousCompletedTick) {
        boolean opens = opensEpoch(slot);
        if (!due(last, memo(epoch), opens)) return false;
        // A resident detector may have missed the boundary while its chunk was not ticking.
        // Catch up only if the island itself did not complete a unit in this epoch.
        return opens || previousCompletedTick == Long.MIN_VALUE || epochAt(previousCompletedTick) != epoch;
    }

    public static long memo(long epoch) {
        return -2 - epoch; // Disjoint from normal wall epochs and the initial sentinel.
    }

    /**
     * Is a detector due that last updated in the epoch {@code last}, now that {@code now} runs (both a
     * {@link #memo} or a wall epoch)? One that was just placed or loaded, or that the other gate served until
     * now, has no epoch to compare: like vanilla's, it waits for the tick that opens one.
     */
    public static boolean due(long last, long now, boolean opensEpoch) {
        if (last == now) return false;
        boolean comparable = last != Long.MIN_VALUE && (last < -1) == (now < -1);
        return comparable || opensEpoch;
    }
}
