package com.axalotl.fabrolia.common.mixin.server;

import com.axalotl.fabrolia.common.utils.ProximityPlayerRoster;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import it.unimi.dsi.fastutil.objects.Object2BooleanMap;
import it.unimi.dsi.fastutil.objects.Object2BooleanOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceLinkedOpenHashSet;
import net.minecraft.server.level.PlayerMap;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

import java.util.Iterator;
import java.util.Set;

/** Guard live state with the PlayerMap monitor, never the ChunkMap monitor. */
@Mixin(value = PlayerMap.class, priority = 1500)
public abstract class PlayerMapMixin {

    @Shadow @Final private Object2BooleanMap<ServerPlayer> players;
    @Shadow public abstract Set<ServerPlayer> getAllPlayers();

    @Unique private volatile ProximityPlayerRoster.Snapshot fabrolia$roster;
    @Unique private int fabrolia$rosterMutationDepth;

    @Unique
    public Iterator<ServerPlayer> fabrolia$proximityIterator() {
        var roster = fabrolia$readRoster();
        return roster != null ? roster.iterator() : getAllPlayers().iterator();
    }

    @Unique
    private ProximityPlayerRoster.Snapshot fabrolia$readRoster() {
        var roster = fabrolia$roster;
        if (roster != null) return roster;
        synchronized (this) {
            if (fabrolia$rosterMutationDepth != 0) return null;
            roster = fabrolia$roster;
            if (roster == null) {
                roster = new ProximityPlayerRoster.Snapshot((Object2BooleanOpenHashMap<ServerPlayer>) this.players);
                fabrolia$roster = roster;
            }
            return roster;
        }
    }

    @Unique
    private void fabrolia$beginRosterMutation() {
        fabrolia$roster = null;
        fabrolia$rosterMutationDepth++;
    }

    @WrapMethod(method = "getAllPlayers")
    private synchronized Set<ServerPlayer> fabrolia$snapshotAllPlayers(
            Operation<Set<ServerPlayer>> original) {
        Set<ServerPlayer> live = original.call();
        ReferenceLinkedOpenHashSet<ServerPlayer> snapshot =
                new ReferenceLinkedOpenHashSet<>(live.size());
        snapshot.addAll(live);
        return snapshot;
    }

    @WrapMethod(method = "addPlayer")
    private synchronized void fabrolia$lockedAddPlayer(
            ServerPlayer player, boolean ignored, Operation<Void> original) {
        fabrolia$beginRosterMutation();
        try {
            original.call(player, ignored);
        } finally {
            fabrolia$rosterMutationDepth--;
        }
    }

    @WrapMethod(method = "removePlayer")
    private synchronized void fabrolia$lockedRemovePlayer(
            ServerPlayer player, Operation<Void> original) {
        fabrolia$beginRosterMutation();
        try {
            original.call(player);
        } finally {
            fabrolia$rosterMutationDepth--;
        }
    }

    @WrapMethod(method = "ignorePlayer")
    private synchronized void fabrolia$lockedIgnorePlayer(
            ServerPlayer player, Operation<Void> original) {
        fabrolia$beginRosterMutation();
        try {
            original.call(player);
        } finally {
            fabrolia$rosterMutationDepth--;
        }
    }

    @WrapMethod(method = "unIgnorePlayer")
    private synchronized void fabrolia$lockedUnIgnorePlayer(
            ServerPlayer player, Operation<Void> original) {
        fabrolia$beginRosterMutation();
        try {
            original.call(player);
        } finally {
            fabrolia$rosterMutationDepth--;
        }
    }

    @WrapMethod(method = "ignoredOrUnknown")
    private boolean fabrolia$lockedIgnoredOrUnknown(ServerPlayer player, Operation<Boolean> original) {
        if (ProximityPlayerRoster.isNative(this)) {
            var roster = fabrolia$readRoster();
            if (roster != null) return roster.ignoredOrUnknown(player);
        }
        synchronized (this) {
            return original.call(player);
        }
    }

    @WrapMethod(method = "ignored")
    private boolean fabrolia$lockedIgnored(ServerPlayer player, Operation<Boolean> original) {
        if (ProximityPlayerRoster.isNative(this)) {
            var roster = fabrolia$readRoster();
            if (roster != null) return roster.ignored(player);
        }
        synchronized (this) {
            return original.call(player);
        }
    }
}
