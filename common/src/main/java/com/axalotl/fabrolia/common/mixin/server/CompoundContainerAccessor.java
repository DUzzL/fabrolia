package com.axalotl.fabrolia.common.mixin.server;

import net.minecraft.world.CompoundContainer;
import net.minecraft.world.Container;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** One of the two chests of a double chest ({@code PlayerRemoteState}). */
@Mixin(CompoundContainer.class)
public interface CompoundContainerAccessor {
    @Accessor("container1")
    Container fabrolia$first();
}
