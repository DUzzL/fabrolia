package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.level.ServerPlayer;
import java.util.Objects;

/**
 * Owner-lane hand-off for Carpet's {@code /player} mutations. Kept outside the {@code .mixin}
 * package because Mixin forbids transformed targets from loading ordinary helpers from it.
 *
 * <p>Carpet runs {@code EntityPlayerActionPack.onUpdate()} at the head of {@code ServerPlayer.tick()}
 * (on the island under A5), so {@code PlayerCommand.manipulate} cannot mutate the action pack
 * inline on Main or from a foreign worker. Enqueueing onto A5's per-player Main FIFO preserves order
 * across migrations; disconnects drain queued commands first, and command exceptions log as in vanilla.
 */
public final class CarpetPlayerMutationRouter {

    private static final String CARPET_FAKE = "carpet.patches.EntityPlayerMPFake";

    private CarpetPlayerMutationRouter() {}

    /** Returns {@code true} if A5 accepted (or dropped on disconnect) the mutation; {@code false} to run inline. */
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
