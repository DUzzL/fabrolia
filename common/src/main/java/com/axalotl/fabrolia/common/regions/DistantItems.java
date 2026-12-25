package com.axalotl.fabrolia.common.regions;

import net.minecraft.world.entity.player.Player;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Mod access to a distant player's inventory from another island.
 *
 * <p>A read-compute-write sequence can race with the player moving or dropping the stack, duplicating or
 * losing items. A slot write therefore grants the next {@link #LOOKS_PER_WRITE} reads of that player
 * Main's global hold ({@link IslandMainCall#look}) so the read and following write share one hold; the
 * first write runs immediately.
 */
public final class DistantItems {

    /** Five seconds of a machine that looks in every tick and finds nothing to do. */
    private static final int LOOKS_PER_WRITE = 100;

    private static final String LOOK = "a look at a distant player's items";
    private static final String CHANGE = "a change of a distant player's items";

    /** Per player into whose slots a mod wrote from another island after a look: the looks that still get the hold. */
    private static final Map<UUID, Integer> WRITTEN = new ConcurrentHashMap<>();

    private DistantItems() {
    }

    /** Before the items of {@code player} are read. A player's own tick does that more than a hundred times. */
    public static void look(Player player) {
        if (!(Thread.currentThread() instanceof RegionWorkerThread worker) || worker.onlyGlances
                || !isDistant(worker, player)) return;
        worker.seenPlayers.add(player);
        UUID id = player.getUUID();
        if (WRITTEN.containsKey(id) && !IslandMainCall.lookGoesOn()
                && WRITTEN.computeIfPresent(id, (key, looks) -> looks > 0 ? looks - 1 : null) != null) {
            IslandMainCall.look(LOOK);
        }
    }

    /** A change that looks for itself, such as an item to add. */
    public static <T> T change(Player player, Supplier<T> change) {
        return Thread.currentThread() instanceof RegionWorkerThread worker && isDistant(worker, player)
                ? IslandMainCall.callNow(CHANGE, change) : change.get();
    }

    /** A change of one slot. It relies on the look before it, unless nobody looked. */
    public static <T> T changeSlot(Player player, Supplier<T> change) {
        if (!(Thread.currentThread() instanceof RegionWorkerThread worker) || !isDistant(worker, player)) {
            return change.get();
        }
        if (!worker.seenPlayers.contains(player)) return IslandMainCall.callNow(CHANGE, change);
        WRITTEN.put(player.getUUID(), LOOKS_PER_WRITE);
        return IslandMainCall.changeSeen(CHANGE, change);
    }

    /**
     * Around vanilla's own code that looks at every player, near or far, and changes nothing: the choice of a target
     * and a map that several players carry. Both do so in every tick.
     *
     * @return what to pass at the end
     */
    public static boolean onlyGlance(boolean glances) {
        if (!(Thread.currentThread() instanceof RegionWorkerThread worker)) return false;
        boolean outer = worker.onlyGlances;
        worker.onlyGlances = glances;
        return outer;
    }

    /** For the next server in this JVM, which may have other mods. */
    static void reset() {
        WRITTEN.clear();
    }

    private static boolean isDistant(RegionWorkerThread worker, Player player) {
        return player != null && worker.turnPlayer != player && ForeignEntityEffects.isForeign(player);
    }
}
