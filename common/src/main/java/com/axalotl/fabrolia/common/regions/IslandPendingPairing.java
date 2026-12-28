package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;

/** Exact viewer/session identity staged for an owner-venue membership commit. */
public sealed class IslandPendingPairing permits IslandPendingPairing.Removal {
    public enum Intent { PRESENT, REMOVE }

    private final ServerPlayer player;
    private final ServerGamePacketListenerImpl listener;
    private final Intent intent;

    public IslandPendingPairing(ServerPlayer player, ServerGamePacketListenerImpl listener, Intent intent) {
        this.player = player;
        this.listener = listener;
        this.intent = intent;
    }

    public ServerPlayer player() { return player; }
    public ServerGamePacketListenerImpl listener() { return listener; }
    public Intent intent() { return intent; }

    /** One captured removal, with the latest wanted pairing on the same listener behind it. Tracker-locked. */
    public static final class Removal extends IslandPendingPairing {
        public IslandPendingPairing wanted;
        public long order;
        public long triedInDrain;
        public boolean removing;
        public boolean enterNative;

        public Removal(ServerPlayer player, ServerGamePacketListenerImpl listener, long order) {
            super(player, listener, Intent.REMOVE);
            this.order = order;
        }
    }

    /** Cache on the entity, never the listener (which can outlive it across respawn). */
    public interface Source {
        IslandPendingPairing fabrolia$presentPairing();
    }

    public static IslandPendingPairing present(ServerPlayer player) {
        return player instanceof Source source ? source.fabrolia$presentPairing()
                : new IslandPendingPairing(player, player.connection, Intent.PRESENT);
    }

    public boolean matchesExactly(ServerPlayer candidate) {
        return candidate == player && candidate != null
                && candidate.connection == listener
                && listener != null && listener.player == player;
    }

    /** Removal authenticates its captured listener even after that listener takes a successor. */
    public boolean matchesRemovalPlayer(ServerPlayer candidate) {
        return candidate == player && listener != null;
    }
}
