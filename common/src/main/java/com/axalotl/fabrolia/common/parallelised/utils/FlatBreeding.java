package com.axalotl.fabrolia.common.parallelised.utils;

import com.axalotl.fabrolia.common.config.FabroliaConfig;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import net.minecraft.world.entity.animal.Animal;

/**
 * One birth per pair while every entity ticks as its own pool task ({@code enableRegionThreading = false}). There both
 * partners can find the other in love at the same time.
 *
 * <p>Regions tick a pair one after the other, as vanilla does. Vanilla's own checks are enough there, and which of the
 * two animals has the young must not be decided here: often only one of them can. The partner of a sitting cat has no
 * goal of its own, and {@code AnimalMakeLove} runs in the animal that began it.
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
