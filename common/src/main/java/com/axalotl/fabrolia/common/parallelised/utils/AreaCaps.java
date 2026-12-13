package com.axalotl.fabrolia.common.parallelised.utils;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;

/**
 * One level, including its independent islands and Main. All operations linearize
 * on this object's monitor. Player and entity references are opaque identities;
 * no game methods or callbacks run under the monitor. Chunks outside every
 * window still contribute when a player later moves into range.
 */
public final class AreaCaps<P, E> {
    private static final class Window {
        final long center;
        final int[] totals;
        int users;

        Window(long center, int categories) {
            this.center = center;
            this.totals = new int[categories];
        }
    }

    private static final class Cell {
        final ArrayList<Window> windows = new ArrayList<>(1);
        int[] counts;
        int population;
    }

    private record Held(long chunk, int category) {}

    public record Coverage<P>(P player, long center, boolean spectator) {}

    /**
     * Explicit increments through the addon's compatibility API belong to one
     * spawn state, not the live entity ledger. The owning count view serializes
     * accesses including reads by AreaCaps; AreaCaps never takes that lock.
     */
    public static final class Additions<P> {
        private final IdentityHashMap<P, int[]> byPlayer = new IdentityHashMap<>();

        public void increment(P player, int category, int categories) {
            byPlayer.computeIfAbsent(player, p -> new int[categories])[category]++;
        }

        public int count(P player, int category) {
            int[] counts = byPlayer.get(player);
            return counts == null ? 0 : counts[category];
        }
    }

    private final int categories;
    private final Long2ObjectOpenHashMap<Cell> chunks = new Long2ObjectOpenHashMap<>();
    private final Long2ObjectOpenHashMap<Window> windows = new Long2ObjectOpenHashMap<>();
    private final IdentityHashMap<P, Window> players = new IdentityHashMap<>();
    private final IdentityHashMap<E, Held> held = new IdentityHashMap<>();
    private int radius;
    private int coveredChunks;

    public AreaCaps(int categories) {
        this.categories = categories;
    }

    public synchronized void radius(int distance) {
        if (distance == radius) return;
        for (Window w : windows.values()) unlink(w);
        radius = distance;
        for (Window w : windows.values()) {
            Arrays.fill(w.totals, 0);
            link(w);
        }
    }

    /** A null value retains spectator membership without contributing a window. */
    public synchronized void join(P player, long center, boolean spectator) {
        Window old = players.get(player);
        if (!spectator && old != null && old.center == center) return;
        if (old != null) drop(old);
        Window next = null;
        if (!spectator) {
            next = windows.get(center);
            if (next == null) {
                next = new Window(center, categories);
                windows.put(center, next);
                link(next);
            }
            next.users++;
        }
        players.put(player, next);
    }

    public synchronized void move(P player, long center, boolean spectator) {
        if (players.containsKey(player)) join(player, center, spectator);
    }

    public synchronized void leave(P player) {
        Window old = players.remove(player);
        if (old != null) drop(old);
    }

    /** Preserve the addon's explicit range-map update without publishing a
     *  partially replaced roster. Positions and game modes were sampled by the caller. */
    public synchronized void updateCoverage(List<Coverage<P>> roster, int distance) {
        var gone = new IdentityHashMap<>(players);
        radius(distance);
        for (var member : roster) {
            join(member.player(), member.center(), member.spectator());
            gone.remove(member.player());
        }
        for (P player : gone.keySet()) leave(player);
    }

    private void drop(Window w) {
        if (--w.users == 0) {
            windows.remove(w.center);
            unlink(w);
        }
    }

    private static long offset(long key, int dx, int dz) {
        return (((int) key + dx) & 0xffffffffL) | ((long) ((int) (key >>> 32) + dz) << 32);
    }

    private Cell cell(long key) {
        Cell c = chunks.get(key);
        if (c == null) chunks.put(key, c = new Cell());
        return c;
    }

    private void link(Window w) {
        for (int dz = -radius; dz <= radius; dz++) {
            for (int dx = -radius; dx <= radius; dx++) {
                Cell c = cell(offset(w.center, dx, dz));
                if (c.windows.isEmpty()) coveredChunks++;
                c.windows.add(w);
                if (c.population != 0) {
                    for (int i = 0; i < categories; i++) w.totals[i] += c.counts[i];
                }
            }
        }
    }

    private void unlink(Window w) {
        for (int dz = -radius; dz <= radius; dz++) {
            for (int dx = -radius; dx <= radius; dx++) {
                long key = offset(w.center, dx, dz);
                Cell c = chunks.get(key);
                c.windows.remove(w);
                if (c.windows.isEmpty()) {
                    coveredChunks--;
                    if (c.population == 0) chunks.remove(key);
                }
            }
        }
    }

    private void adjust(long key, int category, int delta) {
        Cell c = cell(key);
        if (c.counts == null) c.counts = new int[categories];
        c.counts[category] += delta;
        c.population += delta;
        for (int i = 0; i < c.windows.size(); i++) c.windows.get(i).totals[category] += delta;
        if (c.population == 0 && c.windows.isEmpty()) chunks.remove(key);
    }

    /** A transition from the entity ledger, -1 means absent. A tracking start
     * converts the exact root's reservation instead of charging a second mob. */
    public synchronized void change(E entity, long previous, int before, long next, int after) {
        if (before >= 0) adjust(previous, before, -1);
        if (after >= 0) {
            Held pending = held.remove(entity);
            if (pending != null) {
                if (pending.chunk == next && pending.category == after) return;
                adjust(pending.chunk, pending.category, -1);
            }
            adjust(next, after, 1);
        }
    }

    public boolean full(long key, int category, int cap) {
        return full(key, category, cap, null);
    }

    public synchronized boolean full(long key, int category, int cap, Additions<P> additions) {
        return fullLocked(key, category, cap, additions);
    }

    private boolean fullLocked(long key, int category, int cap, Additions<P> additions) {
        Cell c = chunks.get(key);
        if (c == null) return false;
        for (int i = 0; i < c.windows.size(); i++) {
            if (c.windows.get(i).totals[category] >= cap) return true;
        }
        if (additions != null && !c.windows.isEmpty()) {
            for (var entry : additions.byPlayer.entrySet()) {
                Window w = players.get(entry.getKey());
                if (w != null && c.windows.contains(w) && w.totals[category] + entry.getValue()[category] >= cap) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Atomic recheck across all overlapping windows before finalizeSpawn. */
    public boolean reserve(E entity, long key, int category, int cap) {
        return reserve(entity, key, category, cap, null);
    }

    public synchronized boolean reserve(E entity, long key, int category, int cap, Additions<P> additions) {
        if (fullLocked(key, category, cap, additions)) return false;
        if (held.putIfAbsent(entity, new Held(key, category)) != null) {
            throw new IllegalStateException("Natural spawn root already reserved");
        }
        adjust(key, category, 1);
        return true;
    }

    /** Failed insertion, exception or a root that never became countable. */
    public synchronized void release(E entity) {
        Held pending = held.remove(entity);
        if (pending != null) adjust(pending.chunk, pending.category, -1);
    }

    public synchronized int count(P player, int category) {
        Window w = players.get(player);
        return w == null ? 0 : w.totals[category];
    }

    public synchronized int coveredChunks() { return coveredChunks; }

    /** Debug only; do not expose the live roster to chat callbacks. */
    public synchronized List<P> covering(long key) {
        Cell c = chunks.get(key);
        if (c == null || c.windows.isEmpty()) return List.of();
        List<P> result = new ArrayList<>();
        players.forEach((p, w) -> {
            if (w != null && c.windows.contains(w)) result.add(p);
        });
        return result;
    }
}
