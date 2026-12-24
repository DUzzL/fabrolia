package com.axalotl.fabrolia.common.mixin.crowd;

import com.axalotl.fabrolia.common.regions.crowd.CrowdGameEventLevel;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.gameevent.EuclideanGameEventListenerRegistry;
import net.minecraft.world.level.gameevent.GameEventListener;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(EuclideanGameEventListenerRegistry.class)
abstract class CrowdGameEventListenerMixin implements CrowdGameEventLevel.ChunkBound {
    @Shadow @Final private ServerLevel level;
    @Shadow @Final private int sectionY;
    @Unique private ChunkPos fabrolia$listenerChunk;

    @Override
    public void fabrolia$bindListenerChunk(ChunkPos pos) {
        fabrolia$listenerChunk = pos;
    }

    @Inject(method = "register", at = @At("HEAD"))
    private void fabrolia$publishRegistration(GameEventListener listener, CallbackInfo ci) {
        // Before either immediate or during-visit registration can become observable.
        ((CrowdGameEventLevel) level).fabrolia$listenerSections().register(fabrolia$listenerChunk, sectionY);
    }
}
