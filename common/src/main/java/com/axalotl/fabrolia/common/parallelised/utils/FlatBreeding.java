package com.axalotl.fabrolia.common.parallelised.utils;

import com.axalotl.fabrolia.common.config.FabroliaConfig;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import net.minecraft.world.entity.animal.Animal;

/**
 * Serialises pair breeding only in flat mode ({@code enableRegionThreading = false}),
 * where both partners can tick concurrently. Region mode ticks them sequentially like vanilla.
 */
public final class FlatBreeding {

    private static final Object LOCK = new Object();

    private FlatBreeding() {
    }

    public static void run(Animal partner, Runnable birth) {
        if (RegionScheduler.isActive() || FabroliaConfig.disabled) {
            birth.run();
            return;
        }
        synchronized (LOCK) {
            // Both vanilla callers have just checked this; the partner's own birth ends it.
            if (partner.isInLove()) {
                birth.run();
            }
        }
    }
}
