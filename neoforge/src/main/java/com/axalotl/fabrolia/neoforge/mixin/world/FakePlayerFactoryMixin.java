package com.axalotl.fabrolia.neoforge.mixin.world;

import com.axalotl.fabrolia.common.regions.IslandModState;
import net.minecraft.server.level.ServerLevel;
import net.neoforged.neoforge.common.util.FakePlayerFactory;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(FakePlayerFactory.class)
public abstract class FakePlayerFactoryMixin {
    /** The factory on Main sees only its own map, not those of machines ticking in other levels. */
    @Inject(method = "unloadLevel", at = @At("RETURN"))
    private static void fabrolia$forgetPlayers(ServerLevel level, CallbackInfo ci) {
        IslandModState.forget(level);
    }
}
