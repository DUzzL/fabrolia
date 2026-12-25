package com.axalotl.fabrolia.common.parallelised.advancement;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.regions.AsyncIslandPlayerTicks;
import com.axalotl.fabrolia.common.regions.ForeignThreadHandoff;
import com.axalotl.fabrolia.common.regions.IslandCommands;
import com.axalotl.fabrolia.common.regions.IslandFunctionScope;
import com.axalotl.fabrolia.common.regions.IslandMainCall;
import com.axalotl.fabrolia.common.regions.PlayerTurnOwnership;
import com.axalotl.fabrolia.common.regions.RegionWorkerThread;
import com.axalotl.fabrolia.common.regions.RegionalPlayerEntityTicksV2;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.util.function.BooleanSupplier;

/**
 * Venue rules for advancement state: {@link #ownsPlayer} permits synchronous owner mutations;
 * {@link #quiescentContext} means physical Main with no concurrently ticking island.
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

    /** Quiescent and outside an owner-local function pass (whose ownership guards reject global work). */
    public static boolean quiescentOutsidePass() {
        return IslandFunctionScope.current() == null && quiescentContext();
    }

    static boolean onPhysicalMain() {
        MinecraftServer server = ParallelProcessor.getServer();
        return server == null || RegionalPlayerEntityTicksV2.isPhysicalServerThread(server);
    }

    /** Runs award/revoke/flush on the player's owner, or fenced on Main for foreign/mod callers. */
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

    /** Runs {@code vanilla} on physical Main while no island ticks, for mod callers. */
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

    private static boolean besideNoIsland() {
        return !(Thread.currentThread() instanceof RegionWorkerThread) && !onPublishedMain();
    }

    private static boolean onPublishedMain() {
        MinecraftServer server = ParallelProcessor.getServer();
        return server != null && RegionalPlayerEntityTicksV2.isPhysicalServerThread(server);
    }

    public static IllegalStateException offOwnerMutation(String operation, ServerPlayer player, Object subject) {
        return new IllegalStateException("PlayerAdvancements." + operation + "(" + subject
                + ") off the player's owner thread: " + PlayerTurnOwnership.describe(player));
    }
}
