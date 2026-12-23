package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.mixin.entity.EntityLevelCallbackAccessor;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntityInLevelCallback;

import java.util.function.BooleanSupplier;

/**
 * An effect that one island's tick has on an entity of another island. Vanilla finds the shooter
 * of a projectile wherever it is, so Thorns, a datapack's {@code post_attack} effect or a mod's
 * answer to a hit can reach a player who left by {@code /home}, a pearl or a portal while the
 * arrow was in the air. Run here, it would write a player whom another worker ticks, and a lethal
 * hit stopped the server (a death is a lifecycle change of its owner).
 *
 * <p>Main has the effect at this point of the island's tick ({@link IslandMainCall}), so that the order
 * and the result are vanilla's.
 */
public final class ForeignEntityEffects {

    private ForeignEntityEffects() {
    }

    /** @return the effect's result; {@code false} where it had to wait until the island tick is over */
    public static boolean apply(Entity target, String label, BooleanSupplier effect) {
        if (Thread.currentThread() instanceof RegionWorkerThread) {
            return isForeign(target)
                    ? IslandMainCall.call(label, effect::getAsBoolean, () -> false) : effect.getAsBoolean();
        }
        if (mainMayChange(target)) return effect.getAsBoolean();
        boolean[] result = new boolean[1];
        AsyncIslandPlayerTicks.runFencedMainMutation(label, () -> result[0] = effect.getAsBoolean());
        return result[0];
    }

    /**
     * Whether the running region worker must not change {@code target} itself: another island ticks it, or
     * Main does while this island cannot hold it. False on every other thread, in the lockstep mode and
     * for an entity that no level has published, such as the fake player with which a machine of a mod acts.
     */
    public static boolean isForeign(Entity target) {
        if (!(Thread.currentThread() instanceof RegionWorkerThread worker) || !IslandMainCall.inIslandTick()
                || !(target.level() instanceof ServerLevel level)) return false;
        // Its own tick goes on here, also after it moved to another island or dimension.
        if (target instanceof ParallelProcessor.TickGuard guard
                && guard.fabrolia$tickLease().get() == worker) return false;
        if (target instanceof ServerPlayer player && AsyncIslandPlayerLifecycle.participatesInLifecycle(player)) {
            return !AsyncIslandPlayerTicks.ownsLifecycleMutation(player);
        }
        if (target instanceof EntityLevelCallbackAccessor published
                && published.fabrolia$getLevelCallback() == EntityInLevelCallback.NULL
                && !(target instanceof ServerPlayer player && isOnline(player))) return false;
        IslandRegistry.PIsland island = IslandMainCall.runningIsland();
        IslandRegistry.PIsland owner = ownerOf(RegionScheduler.forLevel(level), target);
        // Main waits for a worker of the global domain, so only the islands' entities are out of its reach.
        if (island == null) return owner != null;
        return island.domainLevel() != level || owner != island && !CopperIslandClaims.ownsExtra(owner, island);
    }

    /**
     * {@link #isForeign}, or a thread of another mod beside the running islands. Such a thread may change a
     * mob as in vanilla, but a player has a turn of their own that only their owner or Main may interrupt.
     */
    public static boolean isOutOfReach(ServerPlayer player) {
        return isForeign(player) || ForeignThreadHandoff.isForeign(player.level().getServer());
    }

    /** A real player is in no level during a join, a dimension change or a respawn. Main does those. */
    private static boolean isOnline(ServerPlayer player) {
        MinecraftServer server = ParallelProcessor.getServer();
        return server != null && server.getPlayerList().getPlayer(player.getUUID()) == player;
    }

    /** {@link #isForeign} for a ride: it changes both entities. */
    public static boolean eitherForeign(Entity rider, Entity vehicle) {
        return isForeign(rider) || vehicle != null && isForeign(vehicle);
    }

    public static boolean carriesPlayer(Entity vehicle) {
        for (Entity passenger : vehicle.getPassengers()) {
            if (passenger instanceof ServerPlayer || carriesPlayer(passenger)) return true;
        }
        return false;
    }

    /** The island whose tick list holds the entity: its index, which follows its position at the next tick. */
    private static IslandRegistry.PIsland ownerOf(RegionizedServer runtime, Entity target) {
        if (runtime == null) return null;
        long key = target instanceof RegionKeyed keyed ? keyed.fabrolia$getRegionKey() : RegionKeyed.NO_REGION;
        return key == RegionKeyed.NO_REGION
                ? runtime.islandOwnerOfChunk(target.chunkPosition().pack()) : runtime.islandOwnerOfCell(key);
    }

    /** Other threads than Main (a client's, a chunk worker's) keep vanilla's call. */
    private static boolean mainMayChange(Entity target) {
        if (!RegionScheduler.asyncLive() || !(target.level() instanceof ServerLevel level)) return true;
        MinecraftServer server = ParallelProcessor.getServer();
        RegionizedServer runtime = RegionScheduler.forLevel(level);
        if (server == null || !RegionalPlayerEntityTicksV2.isPhysicalServerThread(server)
                || runtime == null || IslandCommands.fenceWindowHeld()) return true;
        IslandRegistry.PIsland owner = runtime.islandOwnerOfChunk(target.chunkPosition().pack());
        return owner == null || IslandCommands.mainHolds(owner);
    }
}
