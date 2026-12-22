package com.axalotl.fabrolia.common.mixin.modwork;

import net.minecraft.server.TickTask;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Whose task it is, for {@link com.axalotl.fabrolia.common.regions.ForeignMainWork}. */
@Mixin(TickTask.class)
public interface TickTaskAccessor {

    @Accessor("runnable")
    Runnable fabrolia$runnable();
}
