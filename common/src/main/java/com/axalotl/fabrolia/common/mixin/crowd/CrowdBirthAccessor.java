package com.axalotl.fabrolia.common.mixin.crowd;

import net.minecraft.world.entity.ai.behavior.VillagerMakeLove;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** When the running pair has its child. */
@Mixin(VillagerMakeLove.class)
public interface CrowdBirthAccessor {
    @Accessor("birthTimestamp")
    long fabrolia$birthTimestamp();
}
