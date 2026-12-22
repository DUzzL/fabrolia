package com.axalotl.fabrolia.common.mixin.entity.behavior;

import net.minecraft.world.entity.ai.behavior.ShufflingList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.List;

/**
 * The live, in-place shuffled entries, for {@link GateBehaviorMixin}. Iterate them; never keep
 * the list or change it.
 */
@Mixin(ShufflingList.class)
public interface ShufflingListEntriesAccessor<U> {
    @Accessor("entries")
    List<ShufflingList.WeightedEntry<U>> fabrolia$entries();
}
