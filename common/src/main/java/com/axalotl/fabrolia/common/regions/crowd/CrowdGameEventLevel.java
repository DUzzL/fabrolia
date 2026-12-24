package com.axalotl.fabrolia.common.regions.crowd;

import java.util.List;
import java.util.concurrent.atomic.AtomicLongArray;
import net.minecraft.world.level.ChunkPos;

/** Published before the first listener in a section can receive an event. */
public interface CrowdGameEventLevel {
    ListenerSections fabrolia$listenerSections();

    interface ChunkBound {
        void fabrolia$bindListenerChunk(ChunkPos pos);
    }

    /** A bounded negative filter, not an alternative to dispatching or checking live listeners. */
    final class ListenerSections {
        private static final int SIDE = 64;
        private static final int UNBOUND = SIDE * SIDE;
        private static final int ANY = UNBOUND + 1;
        private final AtomicLongArray columns = new AtomicLongArray(ANY + 1);
        private static volatile boolean nativeDispatcher = true;

        public static void observeTargets(List<String> targets, String mixin) {
            if (mixin.startsWith("com.axalotl.fabrolia.common.mixin.")
                    || mixin.equals("net.caffeinemc.mods.lithium.mixin.world.game_events.dispatch.GameEventDispatcherMixin")) return;
            if (targets.contains("net.minecraft.world.level.gameevent.GameEventDispatcher")
                    || targets.contains("net.minecraft.world.level.gameevent.EuclideanGameEventListenerRegistry")) {
                nativeDispatcher = false;
            }
        }

        // Fold all three section coordinates modulo 64. Aliasing, movement and unload
        // can only add false positives: no registration ever clears another one's bit.
        private static int column(int x, int z) {
            return (x & (SIDE - 1)) + (z & (SIDE - 1)) * SIDE;
        }

        public void register(ChunkPos chunk, int sectionY) {
            long bit = 1L << sectionY;
            mark(chunk == null ? UNBOUND : column(chunk.x(), chunk.z()), bit);
            mark(ANY, bit);
        }

        private void mark(int index, long bit) {
            long previous;
            do {
                previous = columns.get(index);
                if ((previous & bit) != 0) return;
            } while (!columns.compareAndSet(index, previous, previous | bit));
        }

        public boolean mayReceive(int x, int y, int z, int radius) {
            if (!nativeDispatcher || radius < 0 || radius > 64) return true;
            int first = (y - radius) >> 4;
            int last = (y + radius) >> 4;
            if (last < first || x - radius > x + radius || z - radius > z + radius) return true;
            long mask = Long.rotateLeft(-1L >>> (63 - (last - first)), first);
            if ((columns.get(ANY) & mask) == 0) return false;
            if ((columns.get(UNBOUND) & mask) != 0) return true;
            int maxX = (x + radius) >> 4, maxZ = (z + radius) >> 4;
            for (int sx = (x - radius) >> 4; sx <= maxX; sx++) {
                for (int sz = (z - radius) >> 4; sz <= maxZ; sz++) {
                    if ((columns.get(column(sx, sz)) & mask) != 0) return true;
                }
            }
            return false;
        }
    }
}
