package com.axalotl.fabrolia.common.mixin.c2me;

import com.axalotl.fabrolia.common.regions.RegionalHolderLookup;
import com.axalotl.fabrolia.common.utils.C2meRegionalHolderCompatibility;
import net.minecraft.server.level.ChunkMap;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(ChunkMap.class)
public abstract class FabroliaC2meRegionalHolderProviderMixin implements RegionalHolderLookup.Provider {
    @Override
    public @Nullable RegionalHolderLookup.Source fabrolia$regionalHolderSource() {
        return C2meRegionalHolderCompatibility.source((ChunkMap) (Object) this);
    }
}
