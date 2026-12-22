package com.axalotl.fabrolia.fabric.mixin.server;

import com.axalotl.fabrolia.common.parallelised.utils.PathSearchCompatibility;
import net.fabricmc.fabric.api.registry.LandPathTypeRegistry;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LandPathTypeRegistry.class)
abstract class LandPathTypeRegistryMixin {
    // Position-dependent callbacks can observe both the order and number of block reads.
    @Inject(method = "registerDynamic", at = @At("HEAD"))
    private static void fabrolia$dynamicTypes(CallbackInfo ci) {
        PathSearchCompatibility.disableWalkShortcuts();
    }
}
