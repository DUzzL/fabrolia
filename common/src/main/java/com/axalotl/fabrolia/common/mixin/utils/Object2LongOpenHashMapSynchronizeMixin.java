package com.axalotl.fabrolia.common.mixin.utils;

import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
import org.spongepowered.asm.mixin.Mixin;

/** Registered by {@link SynchronisePlugin} only when the target can still be transformed. */
@Mixin(value = Object2LongOpenHashMap.class, priority = 50000, remap = false)
public class Object2LongOpenHashMapSynchronizeMixin {
}
