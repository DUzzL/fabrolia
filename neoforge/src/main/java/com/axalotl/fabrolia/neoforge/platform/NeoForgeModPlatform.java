package com.axalotl.fabrolia.neoforge.platform;

import com.axalotl.fabrolia.common.platform.ModPlatform;
import com.axalotl.fabrolia.neoforge.config.FabroliaConfig;
import net.neoforged.fml.loading.FMLLoader;
import org.spongepowered.asm.mixin.extensibility.IMixinConfig;

public class NeoForgeModPlatform implements ModPlatform {

    @Override
    public void saveConfig() {
        FabroliaConfig.saveConfig();
    }

    @Override
    public void reloadConfig() {
        FabroliaConfig.reloadConfig();
    }

    @Override
    public boolean isModLoaded(String id) {
        return FMLLoader.getCurrent().getLoadingModList().getModFileById(id) != null;
    }

    @Override
    public String describeMixinOwner(IMixinConfig config) {
        for (var info : FMLLoader.getCurrent().getLoadingModList().getModFiles()) {
            var file = info.getFile();
            if (file.getMixinConfigs().stream().noneMatch(registered -> config.getName().equals(registered.config()))) {
                continue;
            }
            return info.getMods().stream().map(mod -> mod.getDisplayName() + " (" + mod.getModId() + ")")
                    .reduce((left, right) -> left + ", " + right).orElse(config.getName());
        }
        return config.getName();
    }
}