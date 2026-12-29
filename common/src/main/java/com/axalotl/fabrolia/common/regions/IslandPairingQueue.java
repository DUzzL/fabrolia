package com.axalotl.fabrolia.common.regions;

import it.unimi.dsi.fastutil.objects.Reference2ReferenceLinkedOpenHashMap;

/**
 * One tracker's identity FIFO, confined to its monitor. A drain reaches zero
 * even if the next movement pass will refill every slot. Judge fastutil's
 * shrink threshold against demand at the start of the drain, not its tail.
 * Removal still unlinks and clears each pair immediately.
 */
public final class IslandPairingQueue<K, V> extends Reference2ReferenceLinkedOpenHashMap<K, V> {
    private static final int MIN_RETAINED = 256;
    private static final int MAX_RETAINED = 1024;
    private int drainDemand;

    public IslandPairingQueue(int expected) {
        super(expected);
    }

    public V peekFirst() {
        return first < 0 ? null : value[first];
    }

    /** Snapshot the attempt budget, never the contents: callbacks can change the FIFO. */
    public int beginDrain() {
        return drainDemand = size();
    }

    @Override
    protected void rehash(int capacity) {
        if (capacity < n && (capacity < MIN_RETAINED
                || n <= MAX_RETAINED && drainDemand >= maxFill / 4)) return;
        super.rehash(capacity);
    }
}
