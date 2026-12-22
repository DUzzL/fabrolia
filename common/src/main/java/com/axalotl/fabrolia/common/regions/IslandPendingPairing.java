package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;

/**
 * Exact viewer/session identity staged for an owner-venue membership commit.
 *
 * @param reentry the PRESENT staged after this REMOVE, or null. The viewer came back
 *                before the owner committed its removal: its client already dropped the
 *                entity, so the commit removes the old pairing first and only then
 *                re-evaluates visibility. Always null on a PRESENT.
 */
public record IslandPendingPairing(
        ServerPlayer player,
        ServerGamePacketListenerImpl listener,
        Intent intent,
        IslandPendingPairing reentry) {

    // updatePlayer rechecks live visibility at commit, including after a bulk
    // refresh. Whether the viewer was seen at staging cannot affect this action.
    public enum Intent { PRESENT, REMOVE }

    /** Cache on the entity, never the listener (which can outlive it across respawn). */
    public interface Source {
        IslandPendingPairing fabrolia$presentPairing();
    }

    public IslandPendingPairing(ServerPlayer player, ServerGamePacketListenerImpl listener, Intent intent) {
        this(player, listener, intent, null);
    }

    public static IslandPendingPairing present(ServerPlayer player) {
        return player instanceof Source source ? source.fabrolia$presentPairing()
                : new IslandPendingPairing(player, player.connection, Intent.PRESENT);
    }

    public boolean removes() {
        return intent == Intent.REMOVE;
    }

    /** This removal, followed by a re-evaluation of {@code present}. */
    public IslandPendingPairing withReentry(IslandPendingPairing present) {
        return new IslandPendingPairing(player, listener, intent, present);
    }

    public boolean matchesExactly(ServerPlayer candidate) {
        return candidate == player && candidate != null
                && candidate.connection == listener
                && listener != null && listener.player == player;
    }

    /**
     * Removal is keyed by the player object captured by vanilla/VMP, not by
     * the listener's current player field. During respawn/dimension change the
     * listener may already point at the successor while its old pairing still
     * has to be removed from this exact tracker.
     */
    public boolean matchesRemovalPlayer(ServerPlayer candidate) {
        return candidate == player && listener != null;
    }
}
