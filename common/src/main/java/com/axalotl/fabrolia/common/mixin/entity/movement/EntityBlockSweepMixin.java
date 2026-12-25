package com.axalotl.fabrolia.common.mixin.entity.movement;

import com.axalotl.fabrolia.common.parallelised.utils.BlockSweep;
import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.InsideBlockEffectApplier;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

import java.util.List;
import java.util.Optional;

/**
 * Sends a mob's own block walks through {@link BlockSweep}; vanilla's call stays for everything it
 * declines. Another mod that replaces one of these calls keeps it: the hooks are optional.
 */
@Mixin(Entity.class)
public abstract class EntityBlockSweepMixin {

    @Shadow protected abstract AABB makeBoundingBox(Vec3 position);

    @WrapOperation(method = "collide(Lnet/minecraft/world/phys/Vec3;)Lnet/minecraft/world/phys/Vec3;",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/Entity;collideBoundingBox("
                    + "Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/phys/Vec3;"
                    + "Lnet/minecraft/world/phys/AABB;Lnet/minecraft/world/level/Level;Ljava/util/List;)"
                    + "Lnet/minecraft/world/phys/Vec3;"),
            require = 0, allow = 1)
    private Vec3 fabrolia$sweepColliders(Entity source, Vec3 movement, AABB box, Level level,
                                         List<VoxelShape> entityColliders, Operation<Vec3> original) {
        Vec3 swept = BlockSweep.collide(source, movement, box, level, entityColliders);
        return swept != null ? swept : original.call(source, movement, box, level, entityColliders);
    }

    @WrapOperation(method = "checkSupportingBlock",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/Level;findSupportingBlock("
                    + "Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/phys/AABB;)Ljava/util/Optional;"),
            require = 0, allow = 2)
    private Optional<BlockPos> fabrolia$sweepSupport(Level level, Entity source, AABB box,
                                                     Operation<Optional<BlockPos>> original) {
        Optional<BlockPos> support = BlockSweep.findSupportingBlock(level, source, box);
        return support != null ? support : original.call(level, source, box);
    }

    @WrapWithCondition(method = "applyEffectsFromBlocks(Ljava/util/List;Z)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/Entity;checkInsideBlocks("
                    + "Ljava/util/List;Lnet/minecraft/world/entity/InsideBlockEffectApplier$StepBasedCollector;)V"),
            require = 0, allow = 1)
    private boolean fabrolia$skipInertBlocks(Entity self, List<?> movements,
                                             InsideBlockEffectApplier.StepBasedCollector collector) {
        if (!BlockSweep.maySkipInsideBlocks(self)) return true;
        for (Object movement : movements) {
            Vec3 from = ((EntityMovementAccessor) movement).fabrolia$from();
            Vec3 to = ((EntityMovementAccessor) movement).fabrolia$to();
            if (!BlockSweep.insideIsNoOp(self.level(), this.makeBoundingBox(to), from, to)) return true;
        }
        return false;
    }
}
