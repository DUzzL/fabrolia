package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.ParallelProcessor;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;

import java.util.function.BooleanSupplier;

/**
 * An effect that one island's tick has on an entity of another island. Vanilla finds the shooter
 * of a projectile wherever it is, so Thorns, a datapack's {@code post_attack} effect or a mod's
 * answer to a hit can reach a player who left by {@code /home}, a pearl or a portal while the
 * arrow was in the air. Run here, it would write a player whom another worker ticks, and a lethal
 * hit stopped the server (a death is a lifecycle change of its owner).
 *
 * <p>The island's coordinator parks at this point of its tick and Main runs the effect under the
 * all-island fence, so that the order and the result are vanilla's ({@link EnchantmentFunctionRouting}
 * does the same for functions). A parallel entity helper cannot park. There the effect runs on
 * Main after this island tick and reports no result.
 */
public final class ForeignEntityEffects {

    private ForeignEntityEffects() {
    }

    /**
     * @param level the level whose tick has the effect
     * @return the effect's result; {@code false} where it had to be left to Main
     */
    public static boolean apply(ServerLevel level, Entity target, String label, BooleanSupplier effect) {
        if (mayChange(target)) return effect.getAsBoolean();
        if (!(Thread.currentThread() instanceof RegionWorkerThread)) {
            boolean[] result = new boolean[1];
            AsyncIslandPlayerTicks.runFencedMainMutation(label, () -> result[0] = effect.getAsBoolean());
            return result[0];
        }
        RegionizedServer runtime = RegionScheduler.forLevel(level);
        IslandRegistry.PIsland coordinator = runtime == null
                ? null : IslandCommands.exclusiveCoordinatorIsland(level);
        if (coordinator != null) {
            return IslandCommands.routeFencedIslandBody(runtime, coordinator, label, () -> {
                boolean[] result = new boolean[1];
                IslandFunctionScope.runUnscoped(() -> result[0] = effect.getAsBoolean());
                return result[0];
            });
        }
        RegionScheduler.enqueueMainOnlyLater(
                () -> AsyncIslandPlayerTicks.runFencedMainMutation(label, effect::getAsBoolean));
        return false;
    }

    /** Whether the running thread may change {@code target} now. Other threads than Main and the
     * region workers (a client's, a chunk worker's) keep vanilla's call. */
    static boolean mayChange(Entity target) {
        if (!RegionScheduler.asyncLive() || !(target.level() instanceof ServerLevel level)) return true;
        RegionizedServer runtime = RegionScheduler.forLevel(level);
        if (Thread.currentThread() instanceof RegionWorkerThread worker) {
            EpochDomain domain = worker.currentDomain;
            if (domain == null && worker.currentRegion != null) domain = worker.currentRegion.domain;
            IslandRegistry.PIsland island = domain == null ? null : domain.owner;
            // The lockstep pass has no islands; nothing else ticks beside it.
            if (island == null) return true;
            if (target instanceof ServerPlayer player
                    && AsyncIslandPlayerLifecycle.participatesInLifecycle(player)
                    && !AsyncIslandPlayerTicks.ownsLifecycleMutation(player)) return false;
            if (runtime == null || island.domainLevel() != level) return false;
            IslandRegistry.PIsland owner = runtime.islandOwnerOfChunk(target.chunkPosition().pack());
            return owner == island || owner != null && CopperIslandClaims.ownsExtra(owner, island);
        }
        MinecraftServer server = ParallelProcessor.getServer();
        if (server == null || !RegionalPlayerEntityTicksV2.isPhysicalServerThread(server)
                || runtime == null || IslandCommands.fenceWindowHeld()) return true;
        IslandRegistry.PIsland owner = runtime.islandOwnerOfChunk(target.chunkPosition().pack());
        return owner == null || IslandCommands.mainHolds(owner);
    }
}
