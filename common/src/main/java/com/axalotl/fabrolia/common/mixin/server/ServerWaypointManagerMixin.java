package com.axalotl.fabrolia.common.mixin.server;

import com.axalotl.fabrolia.common.regions.NetherPortalPlayerAccess;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.waypoints.ServerWaypointManager;
import net.minecraft.world.waypoints.WaypointTransmitter;
import org.spongepowered.asm.mixin.Mixin;

/**
 * Synchronizes the level-wide waypoint manager with its instance monitor (cross-region shared state,
 * so a per-region tick lock is unsound) and defers metadata updates during portal handoffs.
 */
@Mixin(ServerWaypointManager.class)
public abstract class ServerWaypointManagerMixin {

    @WrapMethod(method = "trackWaypoint(Lnet/minecraft/world/waypoints/WaypointTransmitter;)V")
    private void fabrolia$trackWaypoint(WaypointTransmitter transmitter, Operation<Void> original) {
        var metadata = NetherPortalPlayerAccess.metadataOwner(transmitter);
        if (metadata != null && metadata.deferMetadata(() -> {
            synchronized (this) { original.call(transmitter); }
        })) return;
        synchronized (this) { original.call(transmitter); }
    }

    @WrapMethod(method = "updateWaypoint(Lnet/minecraft/world/waypoints/WaypointTransmitter;)V")
    private void fabrolia$updateWaypoint(WaypointTransmitter transmitter, Operation<Void> original) {
        var metadata = NetherPortalPlayerAccess.metadataOwner(transmitter);
        if (metadata != null && metadata.deferMetadata(() -> {
            synchronized (this) { original.call(transmitter); }
        })) return;
        synchronized (this) { original.call(transmitter); }
    }

    @WrapMethod(method = "untrackWaypoint(Lnet/minecraft/world/waypoints/WaypointTransmitter;)V")
    private void fabrolia$untrackWaypoint(WaypointTransmitter transmitter, Operation<Void> original) {
        var metadata = NetherPortalPlayerAccess.metadataOwner(transmitter);
        if (metadata != null && metadata.deferMetadata(() -> {
            synchronized (this) { original.call(transmitter); }
        })) return;
        synchronized (this) { original.call(transmitter); }
    }

    @WrapMethod(method = "addPlayer")
    private void fabrolia$addPlayer(ServerPlayer player, Operation<Void> original) {
        var metadata = NetherPortalPlayerAccess.metadataOwner(player);
        if (metadata != null && metadata.deferMetadata(() -> {
            synchronized (this) { original.call(player); }
        })) return;
        synchronized (this) { original.call(player); }
    }

    @WrapMethod(method = "updatePlayer")
    private void fabrolia$updatePlayer(ServerPlayer player, Operation<Void> original) {
        var metadata = NetherPortalPlayerAccess.metadataOwner(player);
        if (metadata != null && metadata.deferMetadata(() -> {
            synchronized (this) { original.call(player); }
        })) return;
        synchronized (this) { original.call(player); }
    }

    @WrapMethod(method = "removePlayer")
    private void fabrolia$removePlayer(ServerPlayer player, Operation<Void> original) {
        var metadata = NetherPortalPlayerAccess.metadataOwner(player);
        if (metadata != null && metadata.deferMetadata(() -> {
            synchronized (this) { original.call(player); }
        })) return;
        synchronized (this) { original.call(player); }
    }

    @WrapMethod(method = "breakAllConnections")
    private void fabrolia$breakAllConnections(Operation<Void> original) {
        var metadata = NetherPortalPlayerAccess.metadataOwner(null);
        if (metadata != null && metadata.deferMetadata(() -> {
            synchronized (this) { original.call(); }
        })) return;
        synchronized (this) { original.call(); }
    }

    @WrapMethod(method = "remakeConnections")
    private void fabrolia$remakeConnections(WaypointTransmitter transmitter, Operation<Void> original) {
        var metadata = NetherPortalPlayerAccess.metadataOwner(transmitter);
        if (metadata != null && metadata.deferMetadata(() -> {
            synchronized (this) { original.call(transmitter); }
        })) return;
        synchronized (this) { original.call(transmitter); }
    }
}
