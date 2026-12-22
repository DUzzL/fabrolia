package com.axalotl.fabrolia.common.mixin.compat.toms;

import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.gen.Accessor;

/** The place of a connector, for {@link TomsRemoteChannelMixin}. */
@Pseudo
@Mixin(targets = "com.tom.storagemod.components.WorldPos", remap = false)
public interface TomsWorldPosAccessor {

    @Accessor("dim")
    ResourceKey<Level> fabrolia$dim();

    @Accessor("pos")
    BlockPos fabrolia$pos();
}
