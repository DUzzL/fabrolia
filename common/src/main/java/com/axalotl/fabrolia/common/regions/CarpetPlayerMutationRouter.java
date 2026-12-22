package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.level.ServerPlayer;
import java.util.Objects;

/**
 * Owner-lane hand-off for Carpet's {@code /player} mutations.
 *
 * <p>This is deliberately outside Fabrolia's configured {@code .mixin} package.
 * Mixin forbids transformed target classes from directly loading an ordinary helper
 * from a package it owns.
 *
 * <p>Audited against fabric-carpet {@code 26.4+v261209} (pinned in AuditedCarpet).
 * Carpet injects {@code EntityPlayerActionPack.onUpdate()} at the HEAD of
 * {@code ServerPlayer.tick()}.  With A5 that read/update therefore runs on the island,
 * while {@code PlayerCommand.manipulate} would otherwise mutate the same action pack and
 * player immediately on Main.
 *
 * <p>A5's listener-lifetime Main FIFO is the linearization point. Every command for one
 * exact player/listener state appends to the same lane as MAIN-class packets and returns
 * immediately. The rare command may hand one turn to Main; ordinary fake-player ticks
 * remain island-owned. This avoids racing {@code actionPack.onUpdate()}, preserves FIFO
 * across region migration, and prevents a command reached from another island's chat
 * replay from mutating the target inline on that foreign worker.
 *
 * <p>Carpet runs the command at once, so whatever ends the player afterwards comes later than the
 * command: a disconnect runs the waiting commands first. An exception of the command is logged and
 * the server goes on, as vanilla does with a failed command.
 */
public final class CarpetPlayerMutationRouter {

    private static final String CARPET_FAKE = "carpet.patches.EntityPlayerMPFake";

    private CarpetPlayerMutationRouter() {}

    /**
     * @return true when A5 accepted the mutation into the per-player FIFO, or dropped it because
     *         the player is leaving; false only outside the exact supported/enabled A5 envelope,
     *         where the caller retains Carpet's original inline call.
     */
    public static boolean route(ServerPlayer player, Runnable mutation, String operation) {
        Objects.requireNonNull(mutation, "mutation");
        if (!supportedExactClass(player)) return false;

        return AsyncIslandPlayerTicks.enqueueRoutedMutation(player, operation,
                (runtime, region, island) -> mutation.run());
    }

    private static boolean supportedExactClass(ServerPlayer player) {
        if (player == null) return false;
        Class<?> type = player.getClass();
        return type == ServerPlayer.class || CARPET_FAKE.equals(type.getName());
    }
}
