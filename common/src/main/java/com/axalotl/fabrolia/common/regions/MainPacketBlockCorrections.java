package com.axalotl.fabrolia.common.regions;

import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

/**
 * Blocks changed by a packet body that Main runs under an island's claim, sent straight to the
 * acting player.
 *
 * <p>Vanilla handles a player's packets before the level tick and broadcasts their block changes in
 * that tick's chunk slot, ahead of the prediction ACK in the connection tick. An island publishes
 * its holders on its own clock, at its chunk slot ({@code fabrolia$flushIslandBlockUpdates}), which
 * can come after Main sends this player's ACK. Publishing the island's pending holders right after
 * the body restored the order, but it also sent whatever else was pending, at Main's phase: a
 * piston's final block up to a tick early, cutting the client's own push short. The actor therefore
 * gets its own changes directly, as an island replay does through
 * {@code AsyncIslandPlayerTicks.sendPredictedBlockCorrections}, and every watcher follows the
 * island's slot.
 */
public final class MainPacketBlockCorrections {

    private static final ThreadLocal<LongLinkedOpenHashSet> CAPTURE = new ThreadLocal<>();

    private MainPacketBlockCorrections() {}

    /** Called for every block change; a no-op outside {@link #capture}. */
    public static void record(BlockPos pos) {
        LongLinkedOpenHashSet changed = CAPTURE.get();
        if (changed != null && pos != null) changed.add(pos.asLong());
    }

    /**
     * Runs {@code body} and returns the positions it changed, in order. A nested capture also
     * reports its positions to the enclosing one.
     */
    public static LongSet capture(Runnable body) {
        LongLinkedOpenHashSet outer = CAPTURE.get();
        LongLinkedOpenHashSet changed = new LongLinkedOpenHashSet();
        CAPTURE.set(changed);
        try {
            body.run();
        } finally {
            if (outer == null) {
                CAPTURE.remove();
            } else {
                outer.addAll(changed);
                CAPTURE.set(outer);
            }
        }
        return changed;
    }

    /** The caller still holds the claim of the island that owns these blocks. */
    public static void send(ServerPlayer actor, ServerLevel level, LongSet changed) {
        if (changed.isEmpty() || actor.connection == null) return;
        for (LongIterator it = changed.iterator(); it.hasNext();) {
            actor.connection.send(new ClientboundBlockUpdatePacket(level, BlockPos.of(it.nextLong())));
        }
    }
}
