package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;

/** Exact viewer/session identity staged for an owner-venue membership commit. */
public record IslandPendingPairing(
        ServerPlayer player,
        ServerGamePacketListenerImpl listener,
        Intent intent) {

    // updatePlayer rechecks live visibility at commit, including after a bulk
    // refresh. Whether the viewer was seen at staging cannot affect this action.
    // RENEW is a REMOVE followed by a PRESENT: the viewer left and came back before
    // the commit, and its client may have dropped the entity in between (a respawn
    // packet). updatePlayer alone would send nothing to a listener still in seenBy.
    public enum Intent { PRESENT, REMOVE, RENEW }

    /** Cache on the entity, never the listener (which can outlive it across respawn). */
    public interface Source {
        IslandPendingPairing fabrolia$presentPairing();
    }

    public static IslandPendingPairing present(ServerPlayer player) {
        return player instanceof Source source ? source.fabrolia$presentPairing()
                : new IslandPendingPairing(player, player.connection, Intent.PRESENT);
    }

    public IslandPendingPairing withIntent(Intent other) {
        return new IslandPendingPairing(player, listener, other);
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
