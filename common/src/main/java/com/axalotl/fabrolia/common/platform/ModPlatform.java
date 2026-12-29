package com.axalotl.fabrolia.common.platform;

import org.spongepowered.asm.mixin.extensibility.IMixinConfig;

public interface ModPlatform {
    void saveConfig();

    void reloadConfig();

    boolean isModLoaded(String id);

    default String describeMixinOwner(IMixinConfig config) {
        return config.getName();
    }
}