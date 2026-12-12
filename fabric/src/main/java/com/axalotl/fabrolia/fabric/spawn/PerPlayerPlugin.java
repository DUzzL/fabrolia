package com.axalotl.fabrolia.fabric.spawn;

import com.bawnorton.mixinsquared.api.MixinCanceller;
import net.fabricmc.loader.api.FabricLoader;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;

import java.util.List;

/** Don't resolve optional target classes at all when the addon isn't installed. */
public final class PerPlayerPlugin implements IMixinConfigPlugin, MixinCanceller {
    public static final boolean ENABLED = FabricLoader.getInstance().isModLoaded("perplayerspawns");

    @Override public List<String> getMixins() {
        return ENABLED ? List.of("perplayer.ChunkSourceMixin", "perplayer.SpawnStateMixin",
                "perplayer.LocalCapAccess", "perplayer.PlayerCoverageMixin", "perplayer.PlayerSectionMixin",
                "perplayer.SpawnAdmissionMixin", "perplayer.DistanceMapMixin", "perplayer.PlayerSetAccess") : List.of();
    }

    @Override public boolean shouldCancel(List<String> targets, String mixin) {
        // 3.2.2 binds only Main's state and counts accepted mobs twice if the
        // ledger is also running. Keep its global-cap redirect and its radius accessor.
        return ENABLED && (mixin.equals("dev.lambdacraft.perplayerspawns.mixin.ServerChunkCacheMixin")
                || mixin.equals("dev.lambdacraft.perplayerspawns.mixin.NaturalSpawnerSpawnStateMixin"));
    }
}
