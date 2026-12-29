package com.axalotl.fabrolia.common.compat;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;

/**
 * Whether another performance mod applies one of its own mixins.
 *
 * <p>Lithium and VMP let a server owner switch single optimisations off, and other mods can do it too. A
 * Fabrolia mixin that hooks a member such an optimisation adds then has nothing to hook, and the server does not
 * start; one that takes the place of a switched-off part tells the rest of that mod that the part is there.
 * So the companion has to stay out together with its provider. The mod's own config plugin is asked, because
 * only it knows the option, the options that one depends on, and what other mods changed.
 */
public final class OtherModOptions {

    private static final Logger LOGGER = LoggerFactory.getLogger("Fabrolia");

    private OtherModOptions() {}

    /** @param mixin name below Lithium's mixin package, for example {@code block.hopper.HopperBlockEntityMixin} */
    public static boolean lithiumApplies(String mixin) {
        return applies("net.caffeinemc.mods.lithium.common.LithiumMixinPlugin",
                "net.caffeinemc.mods.lithium.mixin." + mixin);
    }

    /** @param mixin name below VMP's mixin package */
    public static boolean vmpApplies(String mixin) {
        return applies("com.ishland.vmp.mixins.VMPMixinPlugin", "com.ishland.vmp.mixins." + mixin);
    }

    public static boolean modernFixPublishesFullEarly(boolean neoForge) {
        return applies("org.embeddedt.modernfix.core.ModernFixMixinPlugin",
                "org.embeddedt.modernfix.common.mixin.bugfix.chunk_deadlock.ChunkMapLoadMixin"
                        + (neoForge ? "_NeoForge" : ""), false);
    }

    /**
     * Mixin creates and loads the plugins of all configs before it applies the first mixin, so the settings are
     * there; these plugins keep them in static fields and look at the mixin's name only. A plugin that cannot be
     * asked (a version that moved it) counts as "applies", the normal case.
     */
    private static boolean applies(String plugin, String mixin) {
        return applies(plugin, mixin, true);
    }

    private static boolean applies(String plugin, String mixin, boolean fallback) {
        try {
            IMixinConfigPlugin judge =
                    (IMixinConfigPlugin) Class.forName(plugin).getDeclaredConstructor().newInstance();
            return judge.shouldApplyMixin("", mixin);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unknown) {
            LOGGER.debug("Cannot ask {} about {}; assuming enabled={}", plugin, mixin, fallback, unknown);
            return fallback;
        }
    }
}
