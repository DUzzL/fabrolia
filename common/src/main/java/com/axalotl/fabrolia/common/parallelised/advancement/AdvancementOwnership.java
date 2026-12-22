package com.axalotl.fabrolia.common.parallelised.advancement;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.regions.AsyncIslandPlayerTicks;
import com.axalotl.fabrolia.common.regions.ForeignThreadHandoff;
import com.axalotl.fabrolia.common.regions.IslandCommands;
import com.axalotl.fabrolia.common.regions.IslandMainCall;
import com.axalotl.fabrolia.common.regions.PlayerTurnOwnership;
import com.axalotl.fabrolia.common.regions.RegionWorkerThread;
import com.axalotl.fabrolia.common.regions.RegionalPlayerEntityTicksV2;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.util.function.BooleanSupplier;

/**
 * Venue rules for advancement state (contract C1).
 *
 * <p>{@link #ownsPlayer}: the current thread may evaluate the player's criteria and
 * mutate its {@code PlayerAdvancements} now ({@link PlayerTurnOwnership}). Award, revoke
 * and flush run synchronously there with vanilla's return value. Another mod may ask for
 * them elsewhere, as vanilla allows: see {@link #mutateOnOwner}.
 *
 * <p>{@link #quiescentContext}: the current thread runs with no concurrently
 * ticking island — physical Main holding the global fence, or physical Main with
 * no live island. Everything advancement-related runs
 * there exactly as vanilla, including reward functions and announcements.
 */
public final class AdvancementOwnership {

    private static final String LABEL = "an advancement change";

    private AdvancementOwnership() {}

    public static boolean ownsPlayer(ServerPlayer player) {
        return PlayerTurnOwnership.currentThreadOwns(player);
    }

    public static boolean quiescentContext() {
        if (!onPhysicalMain()) return false;
        return !IslandCommands.requiresMainFence() || IslandCommands.fenceWindowHeld();
    }

    /**
     * Quiescent AND outside an owner-local function pass. Inside a pass, work
     * run "now" is either queued into the pass's ExecutionContext or executed
     * under its ownership guards (vanilla nests a function call inside the
     * active context), so the vanilla shortcut never applies there: reward
     * functions, loot and announcements take the routing point's decision.
     */
    public static boolean quiescentOutsidePass() {
        return com.axalotl.fabrolia.common.regions.IslandFunctionScope.current() == null
                && quiescentContext();
    }

    /** Physical Main (or the logical server thread when no server is published yet). */
    static boolean onPhysicalMain() {
        MinecraftServer server = ParallelProcessor.getServer();
        return server == null || RegionalPlayerEntityTicksV2.isPhysicalServerThread(server);
    }

    /**
     * C1 award/revoke/flush body: runs {@code vanilla} synchronously on the player's owner and
     * returns its exact result. For the code of another mod physical Main becomes the owner for
     * the length of the body: its tick handler or task takes the all-island fence, and a call in
     * the tick of another island or on a thread of the mod itself goes to Main at this point
     * ({@link IslandMainCall}). A region worker outside an island's tick is rejected before vanilla
     * is entered.
     */
    public static boolean mutateOnOwner(String operation, ServerPlayer player, Object subject,
                                        BooleanSupplier vanilla) {
        if (ownsPlayer(player)) return vanilla.getAsBoolean();
        if (ForeignThreadHandoff.isForeign(ParallelProcessor.getServer())) {
            return IslandMainCall.call(LABEL, () -> mutateOnOwner(operation, player, subject, vanilla), () -> false);
        }
        if (besideNoIsland()) return vanilla.getAsBoolean();
        if (!IslandMainCall.inIslandTick() && !onPublishedMain()) throw offOwnerMutation(operation, player, subject);
        boolean[] result = new boolean[1];
        runQuiescent(operation, () -> result[0] = vanilla.getAsBoolean());
        return result[0];
    }

    /** Runs {@code vanilla} on physical Main while no island ticks, for the code of another mod. */
    public static void runQuiescent(String operation, Runnable vanilla) {
        if (quiescentContext()) {
            vanilla.run();
        } else if (ForeignThreadHandoff.isForeign(ParallelProcessor.getServer())) {
            IslandMainCall.run(LABEL, () -> runQuiescent(operation, vanilla));
        } else if (besideNoIsland()) {
            vanilla.run();
        } else if (IslandMainCall.inIslandTick()) {
            IslandMainCall.run(LABEL, vanilla);
        } else if (onPublishedMain()) {
            AsyncIslandPlayerTicks.runFencedMainMutation(LABEL, vanilla);
        } else {
            throw new IllegalStateException("PlayerAdvancements." + operation + " outside quiescent Main ownership");
        }
    }

    /** A mod's or the client's thread while no island runs. Vanilla has no rule for it. */
    private static boolean besideNoIsland() {
        return !(Thread.currentThread() instanceof RegionWorkerThread) && !onPublishedMain();
    }

    private static boolean onPublishedMain() {
        MinecraftServer server = ParallelProcessor.getServer();
        return server != null && RegionalPlayerEntityTicksV2.isPhysicalServerThread(server);
    }

    /** Off-owner mutation of a player's advancements: no deferral, no fabricated result. */
    public static IllegalStateException offOwnerMutation(String operation, ServerPlayer player, Object subject) {
        return new IllegalStateException("PlayerAdvancements." + operation + "(" + subject
                + ") off the player's owner thread: " + PlayerTurnOwnership.describe(player));
    }
}
