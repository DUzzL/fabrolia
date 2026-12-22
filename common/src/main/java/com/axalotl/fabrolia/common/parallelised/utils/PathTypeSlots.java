package com.axalotl.fabrolia.common.parallelised.utils;

import net.minecraft.world.level.pathfinder.PathType;

import java.util.concurrent.locks.StampedLock;

/** Protect the two vanilla arrays as one direct-mapped cache. One instance per level. */
public final class PathTypeSlots {
    private final long[] positions;
    private final PathType[] types;
    private final StampedLock[] stripes = new StampedLock[32];

    public PathTypeSlots(long[] positions, PathType[] types) {
        this.positions = positions;
        this.types = types;
        for (int i = 0; i < stripes.length; i++) stripes[i] = new StampedLock();
    }

    private StampedLock stripe(int index) {
        return stripes[index & (stripes.length - 1)];
    }

    /** Capture before reading the block. No lock may span a world lookup or a mod callback. */
    public long beginRead(int index) {
        return stripe(index).tryOptimisticRead();
    }

    public PathType get(int index, long key, long stamp) {
        if (stamp == 0 || positions[index] != key) return null;
        PathType type = types[index];
        return type != null && stripe(index).validate(stamp) ? type : null;
    }

    /** A collision or invalidation during the lookup makes this result private to the caller. */
    public void publish(int index, long key, long stamp, PathType type) {
        if (stamp == 0) return;
        StampedLock stripe = stripe(index);
        long write = stripe.tryConvertToWriteLock(stamp);
        if (write == 0) return;
        try {
            positions[index] = key;
            types[index] = type;
        } finally {
            stripe.unlockWrite(write);
        }
    }

    public void invalidate(int index, long key) {
        // Always advance the stamp: the key being invalidated can still be computing
        // while the slot is empty or contains a different position.
        StampedLock stripe = stripe(index);
        long write = stripe.writeLock();
        try {
            if (positions[index] == key) types[index] = null;
        } finally {
            stripe.unlockWrite(write);
        }
    }
}
