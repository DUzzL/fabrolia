package com.axalotl.fabrolia.common.mixin.mobs;

import com.axalotl.fabrolia.common.regions.MobTurn;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.RandomSequences;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.InsideBlockEffectApplier;
import net.minecraft.world.entity.Leashable;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.animal.bee.Bee;
import net.minecraft.world.entity.animal.golem.IronGolem;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Zoglin;
import net.minecraft.world.entity.monster.breeze.BreezeUtil;
import net.minecraft.world.entity.monster.hoglin.Hoglin;
import net.minecraft.world.entity.vehicle.minecart.AbstractMinecart;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BasePressurePlateBlock;
import net.minecraft.world.level.block.TripWireBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(Entity.class)
abstract class MobActionMixin {
    // Field initialisers allocate randomness and UUIDs before the constructor body assigns an id.
    @Inject(method = "<init>*", at = @At(value = "FIELD", opcode = Opcodes.PUTFIELD,
            target = "Lnet/minecraft/world/entity/Entity;passengers:Lcom/google/common/collect/ImmutableList;"))
    private void fabrolia$construct(CallbackInfo ci) { MobTurn.gate("spawn"); }

    @Inject(method = "move", at = @At("HEAD"))
    private void fabrolia$moveOther(CallbackInfo ci) {
        if (MobTurn.active() && !MobTurn.owns((Entity) (Object) this)) MobTurn.gate("move-other");
    }
}

@Mixin(LivingEntity.class)
abstract class LivingActionMixin {
    @Inject(method = "remove", at = @At("HEAD"))
    private void fabrolia$remove(CallbackInfo ci) { MobTurn.gate("remove"); }

    @Inject(method = {"dropFromGiftLootTable", "dropFromEntityInteractLootTable"}, at = @At("HEAD"))
    private void fabrolia$loot(CallbackInfoReturnable<Boolean> cir) { MobTurn.gate("loot"); }

}

// The last four do not call super.
@Mixin({LivingEntity.class, Mob.class, IronGolem.class, Hoglin.class, Zoglin.class, Bee.class})
abstract class MobAttackGateMixin {
    @Inject(method = "doHurtTarget", at = @At("HEAD"), cancellable = true)
    private void fabrolia$attack(CallbackInfoReturnable<Boolean> cir) {
        // An earlier turn can have killed the attacker while it waited.
        if (MobTurn.gate("attack") && !((LivingEntity) (Object) this).isAlive()) cir.setReturnValue(false);
    }
}

@Mixin(AbstractMinecart.class)
abstract class MobCartCollisionMixin {
    @Inject(method = "push(Lnet/minecraft/world/entity/Entity;)V", at = @At("HEAD"))
    private void fabrolia$cartMomentum(Entity other, CallbackInfo ci) {
        // The minecart override replaces both velocities; two additive impulses cannot express it.
        if (other instanceof AbstractMinecart) MobTurn.gate("cart collision");
    }
}

@Mixin(BreezeUtil.class)
abstract class MobBreezeViewMixin {
    @WrapOperation(method = "randomPointBehindTarget", at = @At(value = "FIELD",
            target = "Lnet/minecraft/world/entity/LivingEntity;yHeadRot:F"))
    private static float fabrolia$head(LivingEntity target, Operation<Float> original) {
        var state = MobTurn.published(target);
        return state == null ? original.call(target) : state.head();
    }
}

@Mixin(Creeper.class)
abstract class CreeperBlastMixin {
    @Inject(method = "explodeCreeper", at = @At("HEAD"))
    private void fabrolia$blast(CallbackInfo ci) { MobTurn.gate("explosion"); }
}

@Mixin(Leashable.class)
interface MobLeashMixin {
    @Inject(method = {"dropLeash(Lnet/minecraft/world/entity/Entity;ZZ)V",
            "setLeashedTo(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/entity/Entity;Z)V", "restoreLeashFromSave"},
            at = @At("HEAD"))
    private static void fabrolia$changeLeash(CallbackInfo ci) { MobTurn.gate("leash"); }
}

@Mixin(ServerLevel.class)
abstract class MobWorldActionMixin {
    @Inject(method = "addEntity", at = @At("HEAD"))
    private void fabrolia$insert(CallbackInfoReturnable<Boolean> cir) { MobTurn.gate("insert"); }

    @Inject(method = "explode", at = @At("HEAD"))
    private void fabrolia$explode(CallbackInfo ci) { MobTurn.gate("explosion"); }

    @Inject(method = {"blockEvent", "sendBlockUpdated", "updateNeighborsAt", "updateNeighborsAtExceptFromFacing"}, at = @At("HEAD"))
    private void fabrolia$blockNotification(CallbackInfo ci) { MobTurn.gate("neighbor"); }
}

@Mixin(Level.class)
abstract class MobBlockActionMixin {
    @Inject(method = {"removeBlock", "destroyBlock"}, at = @At("HEAD"))
    private void fabrolia$breakBlock(CallbackInfoReturnable<Boolean> cir) { MobTurn.gate("break-block"); }

    @Inject(method = {"setBlockEntity", "removeBlockEntity"}, at = @At("HEAD"))
    private void fabrolia$changeBlockEntity(CallbackInfo ci) { MobTurn.gate("block-entity"); }
}

@Mixin(RandomSequences.class)
abstract class MobLootMixin {
    @Inject(method = "get", at = @At("HEAD"))
    private void fabrolia$namedSequence(CallbackInfoReturnable<?> cir) { MobTurn.gate("named-loot"); }
}

@Mixin({BasePressurePlateBlock.class, TripWireBlock.class})
abstract class MobContactMixin {
    @WrapMethod(method = "entityInside")
    private void fabrolia$contact(BlockState state, Level level, BlockPos pos, Entity actor,
                                  InsideBlockEffectApplier effects, boolean precise, Operation<Void> original) {
        if (!MobTurn.active()) {
            original.call(state, level, pos, actor, effects, precise);
            return;
        }
        // Both blocks act directly, not through the collector. Recheck power and scheduled ticks live.
        BlockPos point = pos.immutable();
        MobTurn.record(() -> {
            BlockState current = level.getBlockState(point);
            if (current.is(state.getBlock())) original.call(current, level, point, actor, effects, precise);
        });
    }
}
