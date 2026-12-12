package com.axalotl.fabrolia.common.regions;

import it.unimi.dsi.fastutil.objects.Reference2ReferenceLinkedOpenHashMap;

/**
 * One tracker's identity FIFO, confined to its monitor. Every island publication
 * drains the queue down to zero. fastutil's removeFirst would halve the table
 * several times on every drain and grow it back on the next movement pass.
 * Start small; retain at most 256 slots (~4 KiB) through a complete drain.
 * The inherited removal still unlinks and clears both references immediately.
 */
public final class IslandPairingQueue<K, V> extends Reference2ReferenceLinkedOpenHashMap<K, V> {
    private static final int RETAINED_SLOTS = 256;

    public IslandPairingQueue(int expected) {
        super(expected);
    }

    @Override
    protected void rehash(int capacity) {
        if (capacity < n && capacity < RETAINED_SLOTS) return;
        super.rehash(capacity);
    }
}
