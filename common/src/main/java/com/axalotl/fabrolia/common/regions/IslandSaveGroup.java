package com.axalotl.fabrolia.common.regions;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

/**
 * Standing Main claim interest across a {@code PlayerList.saveAll} pass so affected islands stop at
 * their next unit boundary in parallel instead of serially between individual player saves. Main still
 * holds at most one claim at a time and preserves vanilla's save order.
 */
public final class IslandSaveGroup {
    private final List<IslandRegistry.PIsland> islands;
    /** {@code islands[0, announced)} hold this group's interest. */
    private int announced;

    private IslandSaveGroup(List<IslandRegistry.PIsland> islands) {
        this.islands = islands;
    }

    /** Announces interest once per distinct non-null island; returns null if none. Caller must {@link #close}. */
    public static <K> IslandSaveGroup open(Iterable<K> keys, Function<? super K, IslandRegistry.PIsland> ownerOf) {
        Set<IslandRegistry.PIsland> owners = Collections.newSetFromMap(new IdentityHashMap<>());
        List<IslandRegistry.PIsland> distinct = new ArrayList<>();
        for (K key : keys) {
            IslandRegistry.PIsland owner = ownerOf.apply(key);
            if (owner != null && owners.add(owner)) distinct.add(owner);
        }
        if (distinct.isEmpty()) return null;
        IslandSaveGroup group = new IslandSaveGroup(distinct);
        try {
            for (IslandRegistry.PIsland island : distinct) {
                island.announceClaimInterest();
                group.announced++;
            }
        } catch (Throwable thrown) {
            IslandCommands.publishAndPropagate(group.close(thrown));
        }
        return group;
    }

    /** Withdraws every announced interest (idempotent); returns {@code primary} or the merged fatal failure. */
    public Throwable close(Throwable primary) {
        Throwable failure = primary;
        while (announced > 0) {
            try {
                islands.get(--announced).withdrawClaimInterest();
            } catch (Throwable cleanup) {
                failure = merge(failure, cleanup);
            }
        }
        return failure;
    }

    private static Throwable merge(Throwable primary, Throwable cleanup) {
        if (primary == null) return RegionScheduler.publishFatalAndSelectWinner(cleanup);
        if (cleanup != primary) {
            try {
                primary.addSuppressed(cleanup);
            } catch (Throwable ignored) {
                // Cleanup diagnostics cannot replace the exact primary.
            }
        }
        return RegionScheduler.publishFatalAndSelectWinner(primary);
    }
}
