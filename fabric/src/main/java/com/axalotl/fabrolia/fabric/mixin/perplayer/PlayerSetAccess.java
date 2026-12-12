package com.axalotl.fabrolia.fabric.mixin.perplayer;

import dev.lambdacraft.perplayerspawns.util.PooledHashSets.PooledObjectLinkedOpenHashSet;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(value = PooledObjectLinkedOpenHashSet.class, remap = false)
public interface PlayerSetAccess {
    @Invoker("add") boolean fabrolia$add(Object player);
}
