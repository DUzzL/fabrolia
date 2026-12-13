package com.axalotl.fabrolia.fabric.mixin.perplayer;

import com.axalotl.fabrolia.common.parallelised.utils.AreaCaps;
import com.axalotl.fabrolia.common.parallelised.utils.SpawnCensus;
import com.axalotl.fabrolia.fabric.spawn.PerPlayerCounts;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(ServerLevel.class)
abstract class LevelCapsMixin implements SpawnCensus.AreaCapsSource {
    @Override
    public AreaCaps<ServerPlayer, Entity> fabrolia$areaCaps() {
        return PerPlayerCounts.of((ServerLevel) (Object) this).caps;
    }
}
