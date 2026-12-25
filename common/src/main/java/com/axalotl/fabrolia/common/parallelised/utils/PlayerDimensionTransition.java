package com.axalotl.fabrolia.common.parallelised.utils;

import com.axalotl.fabrolia.common.regions.AsyncIslandPacketContinuations;
import com.axalotl.fabrolia.common.regions.AsyncIslandPlayerTicks;
import com.axalotl.fabrolia.common.regions.RegionalPlayerEntityTicksV2;
import net.minecraft.server.level.ServerLevel;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.PortalProcessor;
import net.minecraft.world.level.portal.TeleportTransition;
import net.minecraft.util.profiling.Profiler;
import net.minecraft.world.entity.player.Player;

import java.util.IdentityHashMap;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Monitor-synchronized marker for {@code removePlayerImmediately(CHANGED_DIMENSION)} during
 * {@code ServerPlayer.teleport}, so region workers distinguish dimension change from death/logout.
 */
public final class PlayerDimensionTransition {

    // Identity-keyed reentrant depth; monitor also gives workers a JMM acquire over plain removal fields.
    private static final IdentityHashMap<ServerPlayer, Integer> ACTIVE_DEPTH =
            new IdentityHashMap<>();

    private PlayerDimensionTransition() {}

    /** Defer cross-dimension portal resolution and teleport to the player's fenced Main FIFO. */
    public static boolean deferPortal(
            ServerPlayer player, ServerLevel source, PortalProcessor process) {
        if (RegionalPlayerEntityTicksV2.isPhysicalServerThread(source.getServer())) {
            return false;
        }
        var owner = AsyncIslandPacketContinuations.capture(player.connection);
        if (owner == null) return false;
        var portal = process.portal;
        var entry = process.getEntryPosition().immutable();
        // Part of the player's tick: another mod's exception costs this player the connection, as in vanilla.
        return AsyncIslandPacketContinuations.enqueueMain(owner, "player portal",
                () -> AsyncIslandPlayerTicks.runUnderConnectionLoop(player.connection,
                        () -> AsyncIslandPlayerTicks.runFencedMainMutation("player portal", () -> {
                    if (player.level() != source || player.isRemoved() || !player.isAlive()) return;
                    var profiler = Profiler.get();
                    profiler.push("portal");
                    try {
                        TeleportTransition transition = portal.getPortalDestination(source, player, entry);
                        if (transition != null) {
                            player.teleportToPortalDestination(source, transition);
                        }
                    } finally {
                        profiler.pop();
                    }
                })));
    }

    /** Defer first-End-return {@code showEndCredits} removal to the player's fenced Main FIFO. */
    public static boolean deferEndCredits(ServerPlayer player, Runnable credits) {
        if (RegionalPlayerEntityTicksV2.isPhysicalServerThread(player.level().getServer())) {
            return false;
        }
        var owner = AsyncIslandPacketContinuations.capture(player.connection);
        if (owner == null) return false;
        return AsyncIslandPacketContinuations.enqueueMain(owner, "End credits",
                () -> AsyncIslandPlayerTicks.runUnderConnectionLoop(player.connection,
                        () -> AsyncIslandPlayerTicks.runFencedMainMutation("End credits", credits)));
    }

    public static synchronized void enter(ServerPlayer player) {
        ACTIVE_DEPTH.merge(player, 1, Integer::sum);
    }

    public static synchronized void exit(ServerPlayer player) {
        Integer depth = ACTIVE_DEPTH.get(player);
        if (depth == null || depth <= 1) {
            ACTIVE_DEPTH.remove(player);
        } else {
            ACTIVE_DEPTH.put(player, depth - 1);
        }
    }

    /** Recover a transitioning player without racing exit, or fall back to vanilla lookup under the monitor. */
    public static synchronized Player resolvePlayer(
            UUID ownerUuid, Supplier<Player> vanillaLookup) {
        for (ServerPlayer player : ACTIVE_DEPTH.keySet()) {
            if (ownerUuid.equals(player.getUUID())) {
                return player;
            }
        }
        return vanillaLookup.get();
    }

    /** Recheck a failed interaction test under the transition monitor (repairs only {@code CHANGED_DIMENSION}). */
    public static synchronized boolean recheckCanInteractWithLevel(
            ServerPlayer player, BooleanSupplier vanillaCheck) {
        if (!ACTIVE_DEPTH.containsKey(player)) {
            return vanillaCheck.getAsBoolean();
        }
        return transitionCanInteractWithLevel(
                player.getHealth(), player.isSpectator(),
                player.getRemovalReason(), vanillaCheck);
    }

    static boolean transitionCanInteractWithLevel(
            float health, boolean spectator, Entity.RemovalReason removalReason,
            BooleanSupplier vanillaCheck) {
        if (health <= 0.0F || spectator) {
            return false;
        }
        return removalReason == Entity.RemovalReason.CHANGED_DIMENSION
                || (removalReason == null && vanillaCheck.getAsBoolean());
    }

    public static synchronized boolean contains(ServerPlayer player) {
        return ACTIVE_DEPTH.containsKey(player);
    }
}
