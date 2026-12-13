package com.axalotl.fabrolia.common.parallelised.utils;

import com.axalotl.fabrolia.api.utils.SnapshotList;
import com.axalotl.fabrolia.common.regions.IslandClock;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.targeting.TargetingConditions;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * Immutable per-generation player census and chunk buckets for producer preflight.
 *
 * <p>Rebuilt under real global ownership, then read-only. Buckets describe the
 * captured positions, not current membership or a bound on arbitrary native
 * callbacks. Admission also validates the live census, current positions and
 * actual target claims. Runtime queries retain native live-list traversal.
 */
public final class PlayerChunkIndex {

    private static final ConcurrentHashMap<ServerLevel, PlayerChunkIndex> BY_LEVEL =
            new ConcurrentHashMap<>();

    /** Level-unload teardown (audit #9). */
    public static void onLevelUnload(ServerLevel level) {
        BY_LEVEL.remove(level);
    }
    /** Probe margin over the query radius: covers intra-tick drift. */
    private static final double MARGIN = 16.0;

    private final Long2ObjectOpenHashMap<ArrayList<ServerPlayer>> buckets =
            new Long2ObjectOpenHashMap<>(64);
    private final Reference2IntOpenHashMap<ServerPlayer> ordinals =
            new Reference2IntOpenHashMap<>(64);
    private List<ServerPlayer> players = List.of();
    /**
     * Worker-context-free W-clock heartbeat of the snapshot. {@code ServerLevel#getGameTime()}
     * is deliberately not used here: island workers observe their owner-local L
     * clock through Fabrolia's redirect, while Main builds the snapshot on wall
     * time W.  Comparing W with L made the index permanently unusable on every
     * autonomous island and silently restored the O(players) vanilla scan.
     */
    private long builtAtWallTime = Long.MIN_VALUE;

    private PlayerChunkIndex() {
        ordinals.defaultReturnValue(Integer.MAX_VALUE);
    }

    /**
     * Main samples players under its global grant and publishes a complete,
     * immutable structural generation. Existing readers retain that generation;
     * predicates and distances still observe current native player state.
     */
    public static void rebuild(ServerLevel level) {
        PlayerChunkIndex idx = new PlayerChunkIndex();
        List<ServerPlayer> roster = level.players();
        if (roster instanceof SnapshotList<ServerPlayer> live) {
            idx.players = live.pin();
        } else {
            // A foreign list may pin its generation only when obtaining the iterator.
            ArrayList<ServerPlayer> copy = new ArrayList<>();
            for (ServerPlayer p : roster) copy.add(p);
            idx.players = java.util.Collections.unmodifiableList(copy);
        }
        for (int ordinal = 0; ordinal < idx.players.size(); ordinal++) {
            ServerPlayer p = idx.players.get(ordinal);
            long key = bucketKey(Mth.floor(p.getX()) >> 4, Mth.floor(p.getZ()) >> 4);
            ArrayList<ServerPlayer> bucket = idx.buckets.get(key);
            if (bucket == null) {
                bucket = new ArrayList<>(2);
                idx.buckets.put(key, bucket);
            }
            bucket.add(p);
            idx.ordinals.put(p, ordinal);
        }
        idx.builtAtWallTime = IslandClock.wallTime(level);
        BY_LEVEL.put(level, idx);
    }

    /** Immutable membership and order only; player state is live. */
    public List<ServerPlayer> census() {
        return players;
    }

    private boolean currentRoster(ServerLevel level) {
        List<ServerPlayer> live = level.players();
        if (players instanceof SnapshotList.Snapshot<?> pinned) return pinned.isCurrent(live);
        int i = 0;
        for (ServerPlayer player : live) {
            if (i == players.size() || players.get(i++) != player) return false;
        }
        return i == players.size();
    }

    /** Buckets require both the captured wall tick and the same roster. */
    public static PlayerChunkIndex usable(ServerLevel level) {
        PlayerChunkIndex idx = BY_LEVEL.get(level);
        return idx != null && idx.builtAtWallTime == IslandClock.wallTime(level)
                && idx.currentRoster(level) ? idx : null;
    }

    private static long bucketKey(int cx, int cz) {
        return (cx & 0xFFFFFFFFL) | ((cz & 0xFFFFFFFFL) << 32);
    }

    /**
     * Players whose tick-start bucket lies within {@code radius + MARGIN} of
     * (x, z). Each result has an independent structural lifetime: predicates
     * and targeting callbacks may re-enter player queries on the same thread.
     */
    public List<ServerPlayer> candidates(double x, double z, double radius) {
        double r = radius + MARGIN;
        double minX = x - r, maxX = x + r;
        double minZ = z - r, maxZ = z + r;
        // Mth.floor narrows to int and can wrap at the negative saturation
        // boundary. Unrepresentable/NaN bounds must not prune a valid player.
        if (!(minX >= Integer.MIN_VALUE && maxX < Integer.MAX_VALUE
                && minZ >= Integer.MIN_VALUE && maxZ < Integer.MAX_VALUE)) return players;
        int cx0 = Mth.floor(minX) >> 4;
        int cx1 = Mth.floor(maxX) >> 4;
        int cz0 = Mth.floor(minZ) >> 4;
        int cz1 = Mth.floor(maxZ) >> 4;
        // Never enumerate more empty buckets than there are occupied buckets.
        // Huge/infinite radii therefore cost O(players), not O(radius squared).
        long width = (long) cx1 - cx0 + 1;
        long height = (long) cz1 - cz0 + 1;
        if (width <= 0 || height <= 0) return players;
        if (width * height > buckets.size()) return players;
        ArrayList<ServerPlayer> out = new ArrayList<>(8);
        for (int cz = cz0; cz <= cz1; cz++) {
            for (int cx = cx0; cx <= cx1; cx++) {
                ArrayList<ServerPlayer> bucket = buckets.get(bucketKey(cx, cz));
                if (bucket != null) {
                    out.addAll(bucket);
                }
            }
        }
        return out;
    }

    public int ordinalOf(ServerPlayer p) {
        return ordinals.getInt(p);
    }

    @Nullable
    public ServerPlayer nearestPlayer(ServerLevel level, TargetingConditions conditions,
                                      @Nullable LivingEntity source, double range,
                                      double x, double y, double z) {
        List<ServerPlayer> candidates = source != null && range > 0
                ? candidates(source.getX(), source.getZ(), Math.max(range, 2.0))
                : players;
        double best = -1.0;
        int bestOrd = Integer.MAX_VALUE;
        ServerPlayer result = null;
        for (int i = 0, n = candidates.size(); i < n; i++) {
            ServerPlayer p = candidates.get(i);
            if (!conditions.test(level, source, p)) continue;
            double distance = p.distanceToSqr(x, y, z);
            int ordinal = ordinalOf(p);
            if (result == null || distance < best
                    || (distance == best && ordinal < bestOrd)) {
                best = distance;
                bestOrd = ordinal;
                result = p;
            }
        }
        return result;
    }

    /** In encounter order the first tie already wins. No bucket or ordinal
     * lookup. A predicate can re-enter and move a player before its turn. */
    @Nullable
    public static ServerPlayer nearestUnbounded(List<ServerPlayer> live, double x, double y, double z,
                                                @Nullable Predicate<Entity> predicate) {
        ServerPlayer result = null;
        double best = -1.0;
        for (ServerPlayer player : live) {
            if (predicate != null && !predicate.test(player)) continue;
            double distance = player.distanceToSqr(x, y, z);
            if (best == -1.0 || distance < best) {
                best = distance;
                result = player;
            }
        }
        return result;
    }

    @Nullable
    public ServerPlayer nearestPlayer(double x, double y, double z, double maxDistance,
                                      @Nullable Predicate<Entity> predicate) {
        if (maxDistance < 0) return nearestUnbounded(players, x, y, z, predicate);
        List<ServerPlayer> candidates = candidates(x, z, maxDistance);
        double best = -1.0;
        int bestOrd = Integer.MAX_VALUE;
        ServerPlayer result = null;
        for (int i = 0, n = candidates.size(); i < n; i++) {
            ServerPlayer p = candidates.get(i);
            if (predicate != null && !predicate.test(p)) continue;
            double distance = p.distanceToSqr(x, y, z);
            if (distance < maxDistance * maxDistance) {
                int ordinal = ordinalOf(p);
                if (result == null || distance < best
                        || (distance == best && ordinal < bestOrd)) {
                    best = distance;
                    bestOrd = ordinal;
                    result = p;
                }
            }
        }
        return result;
    }
}
