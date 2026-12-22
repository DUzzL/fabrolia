package com.axalotl.fabrolia.common.mixin.compat.toms;

import com.axalotl.fabrolia.common.regions.RemoteLinks;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;

/**
 * Tom's Simple Storage: a cable connector at a beacon looks up the other connectors of its
 * channel every 20 ticks, in the whole level or in other levels, and works with their chests
 * until the next lookup. {@link RemoteLinks} answers whether the two islands already exclude
 * each other; before that the other connector counts as not loaded, so a new link starts to
 * work one lookup later. If a version of the mod no longer has this call, RemoteLinks still
 * learns the link from the first item moved.
 */
@Pseudo
@Mixin(targets = "com.tom.storagemod.inventory.RemoteConnections$Channel", remap = false)
public abstract class TomsRemoteChannelMixin {

    @WrapOperation(method = "findOthers", require = 0, at = @At(value = "INVOKE",
            target = "Lcom/tom/storagemod/components/WorldPos;"
                    + "getBlockEntity(Lnet/minecraft/server/level/ServerLevel;)"
                    + "Lnet/minecraft/world/level/block/entity/BlockEntity;"))
    private BlockEntity fabrolia$linkIslandsFirst(@Coerce Object other, ServerLevel level,
                                                  Operation<BlockEntity> original,
                                                  @Local(argsOnly = true) BlockPos connector) {
        TomsWorldPosAccessor place = (TomsWorldPosAccessor) other;
        ServerLevel otherLevel = level.getServer().getLevel(place.fabrolia$dim());
        if (otherLevel != null && !RemoteLinks.use(level, connector, otherLevel, place.fabrolia$pos())) {
            return null;
        }
        return original.call(other, level);
    }
}
