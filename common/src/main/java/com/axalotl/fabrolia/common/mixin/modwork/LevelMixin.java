package com.axalotl.fabrolia.common.mixin.modwork;

import com.axalotl.fabrolia.common.regions.ForeignMainWork;
import com.axalotl.fabrolia.common.regions.IslandMainCall;
import com.axalotl.fabrolia.common.regions.RegionAccessDetector;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** What code of other mods on Main reads and breaks, see {@link ForeignMainWork}. */
@Mixin(Level.class)
public abstract class LevelMixin {

    @ModifyVariable(method = {
            "getEntities(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/phys/AABB;"
                    + "Ljava/util/function/Predicate;)Ljava/util/List;",
            "getEntities(Lnet/minecraft/world/level/entity/EntityTypeTest;Lnet/minecraft/world/phys/AABB;"
                    + "Ljava/util/function/Predicate;Ljava/util/List;I)V"},
            at = @At("HEAD"), argsOnly = true, require = 2)
    private AABB fabrolia$modLooksForEntities(AABB box) {
        if (ForeignMainWork.open()) ForeignMainWork.readsEntities((Level) (Object) this, box);
        return box;
    }

    @ModifyVariable(method = "getBlockEntity(Lnet/minecraft/core/BlockPos;)"
            + "Lnet/minecraft/world/level/block/entity/BlockEntity;", at = @At("HEAD"), argsOnly = true)
    private BlockPos fabrolia$modLooksAtBlockEntity(BlockPos pos) {
        if (ForeignMainWork.open()) ForeignMainWork.readsBlockEntity((Level) (Object) this, pos);
        return pos;
    }

    /** Route before reading the block: handing off only setBlock can drop it twice. */
    @Inject(method = "destroyBlock(Lnet/minecraft/core/BlockPos;ZLnet/minecraft/world/entity/Entity;I)Z",
            at = @At("HEAD"), cancellable = true)
    private void fabrolia$modBreaksBlock(BlockPos pos, boolean drops, Entity source, int depth,
                                        CallbackInfoReturnable<Boolean> cir) {
        Level level = (Level) (Object) this;
        if (ForeignMainWork.open()) ForeignMainWork.changesBlock(level, pos);
        if (RegionAccessDetector.routesBlockDestruction(level, pos)) {
            BlockPos target = pos.immutable();
            cir.setReturnValue(IslandMainCall.call("a block destruction outside its island",
                    () -> level.destroyBlock(target, drops, source, depth), () -> true));
        }
    }
}
