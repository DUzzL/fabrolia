package com.axalotl.fabrolia.common.utils;

import it.unimi.dsi.fastutil.objects.Object2BooleanOpenHashMap;
import net.minecraft.server.level.PlayerMap;
import net.minecraft.server.level.ServerPlayer;

import java.util.Arrays;
import java.util.Iterator;
import java.util.List;

/** Installed only on an unmodified native PlayerMap. The caller uses next/hasNext only. */
public interface ProximityPlayerRoster {
    Iterator<ServerPlayer> fabrolia$proximityIterator();

    static boolean isNative(Object map) {
        // A subclass can inherit the marker without inheriting vanilla behavior.
        return map.getClass() == PlayerMap.class && map instanceof ProximityPlayerRoster;
    }

    static Iterator<ServerPlayer> iterator(PlayerMap map) {
        if (isNative(map)) {
            return ((ProximityPlayerRoster) (Object) map).fabrolia$proximityIterator();
        }
        return map.getAllPlayers().iterator();
    }

    final class Snapshot {
        private final Object2BooleanOpenHashMap<ServerPlayer> ignored;
        private final List<ServerPlayer> roster;

        public Snapshot(Object2BooleanOpenHashMap<ServerPlayer> players) {
            // A clone preserves both table iteration order and entity-id equality.
            this.ignored = players.clone();
            this.roster = Arrays.asList(this.ignored.keySet().toArray(ServerPlayer[]::new));
        }

        public Iterator<ServerPlayer> iterator() {
            return this.roster.iterator();
        }

        public boolean ignored(ServerPlayer player) {
            return this.ignored.getBoolean(player);
        }

        public boolean ignoredOrUnknown(ServerPlayer player) {
            return this.ignored.getOrDefault(player, true);
        }
    }
}
