package com.axalotl.fabrolia.common.regions;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Mod-facing pre/post hooks around each region's entity tick (coordinator thread, region claim
 * held, scheduler active only). Zero overhead when unregistered; hook failures propagate normally.
 */
public final class RegionTickHooks {

    private static final Logger LOGGER = LoggerFactory.getLogger(RegionTickHooks.class);

    public interface Hook {
        void preEntityTick(Region region);

        void postEntityTick(Region region);
    }

    private static volatile Hook hook;

    private RegionTickHooks() {}

    public static void register(Hook h) {
        hook = h;
        LOGGER.info("Region tick hook registered: {}", h.getClass().getName());
    }

    public static void unregister(Hook h) {
        if (hook == h) {
            hook = null;
        }
    }

    static void firePre(Region region) {
        Hook h = hook;
        if (h == null) return;
        h.preEntityTick(region);
    }

    static void firePost(Region region) {
        Hook h = hook;
        if (h == null) return;
        h.postEntityTick(region);
    }
}
