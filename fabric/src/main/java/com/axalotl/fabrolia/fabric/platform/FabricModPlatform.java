package com.axalotl.fabrolia.fabric.platform;

import com.axalotl.fabrolia.common.platform.ModPlatform;
import com.axalotl.fabrolia.fabric.config.FabroliaConfig;
import net.fabricmc.loader.api.FabricLoader;
import org.spongepowered.asm.mixin.extensibility.IMixinConfig;

public class FabricModPlatform implements ModPlatform {

    @Override
    public void saveConfig() {
        FabroliaConfig.saveConfig();
    }

    @Override
    public void reloadConfig() {
        FabroliaConfig.init();
    }

    @Override
    public boolean isModLoaded(String id) {
        return FabricLoader.getInstance().isModLoaded(id);
    }

    @Override
    public String describeMixinOwner(IMixinConfig config) {
        String id = config.getDecoration("fabric-modId");
        if (id == null) return config.getName();
        return FabricLoader.getInstance().getModContainer(id)
                .map(mod -> mod.getMetadata().getName() + " (" + id + ")")
                .orElse(id);
    }
}