package com.axalotl.fabrolia.common.parallelised.utils;

import java.util.concurrent.atomic.AtomicIntegerArray;

/**
 * Atomic pack reservation for the local per-player mob cap.
 * Fuses the {@code LocalMobCapCalculator.canSpawn} room check with an all-players
 * {@code +pack} reservation so concurrent chunk passes keep the vanilla "cap + one pack" bound.
 */
public final class LocalCapPackReservation {

    /** Slots reserved per approved chunk pass (matches vanilla's max cluster size of 4). */
    public static final int PACK_RESERVE = 4;

    private LocalCapPackReservation() {}

    /** Reserves {@code pack} on all {@code n} players if any has room below {@code cap}; rolls back otherwise. */
    public static boolean tryReserve(AtomicIntegerArray[] counts, int n, int ord, int cap, int pack) {
        boolean anyRoom = false;
        for (int i = 0; i < n; i++) {
            if (counts[i].getAndAdd(ord, pack) < cap) {
                anyRoom = true;
            }
        }
        if (anyRoom) {
            return true;
        }
        for (int i = 0; i < n; i++) {
            counts[i].getAndAdd(ord, -pack);
        }
        return false;
    }

    /** Return an unconsumed pack reservation (real spawns were added via vanilla {@code addMob}). */
    public static void release(AtomicIntegerArray[] counts, int n, int ord, int pack) {
        for (int i = 0; i < n; i++) {
            counts[i].getAndAdd(ord, -pack);
        }
    }
}
