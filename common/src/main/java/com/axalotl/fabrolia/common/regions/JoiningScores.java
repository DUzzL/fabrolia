package com.axalotl.fabrolia.common.regions;

import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundResetScorePacket;
import net.minecraft.network.protocol.game.ClientboundSetScorePacket;
import net.minecraft.server.level.ServerPlayer;

import java.lang.invoke.VarHandle;
import java.util.ArrayList;
import java.util.List;

/**
 * The score changes of islands for the player Main is logging in. {@code placeNewPlayer}
 * sends the whole scoreboard before the player is in the published player list, so a score
 * changed in between was in neither, and the client kept the old number until the next
 * change. Workers leave those packets here, and Main sends them once the player is
 * listed: after the scoreboard, which may have been read before the change.
 *
 * <p>Only score packets are kept. A client accepts them twice and ignores them for an
 * objective it does not have; removing a team member it does not have is an error there.
 */
public final class JoiningScores {

    private static volatile JoiningScores current;

    private final ServerPlayer player;
    private final List<Packet<?>> held = new ArrayList<>();
    private boolean closed;

    private JoiningScores(ServerPlayer player) {
        this.player = player;
    }

    /** Main, right before it reads the scores for {@code player}. */
    public static void begin(ServerPlayer player) {
        current = new JoiningScores(player);
        // Pairs with hold(): either Main reads the new score or the worker sees this login.
        VarHandle.fullFence();
    }

    /**
     * A worker's broadcast after its score change, before it reads the player list.
     * Returns the player that gets the packet later and must be skipped now, or null.
     */
    public static ServerPlayer hold(Packet<?> packet) {
        if (!(packet instanceof ClientboundSetScorePacket) && !(packet instanceof ClientboundResetScorePacket)) {
            return null;
        }
        VarHandle.fullFence();
        JoiningScores joining = current;
        if (joining == null) return null;
        synchronized (joining) {
            if (joining.closed) return null;
            joining.held.add(packet);
            return joining.player;
        }
    }

    /** Main, after the player list with the new player is published. */
    public static void deliver(ServerPlayer player) {
        JoiningScores joining = current;
        if (joining == null || joining.player != player) return;
        synchronized (joining) {
            // Under the monitor: a later change of the same score is sent directly, behind these.
            for (Packet<?> packet : joining.held) joining.player.connection.send(packet);
            joining.close();
        }
    }

    /** Main, at the end of every login, also one that failed. */
    public static void end(ServerPlayer player) {
        JoiningScores joining = current;
        if (joining == null || joining.player != player) return;
        synchronized (joining) {
            joining.close();
        }
        current = null;
    }

    private void close() {
        closed = true;
        held.clear();
    }
}
