package com.axalotl.fabrolia.common.mixin.entity;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.regions.NetherPortalTransfers;
import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.vehicle.minecart.AbstractMinecart;
import net.minecraft.world.entity.vehicle.minecart.MinecartBehavior;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Excludes pending portal-transfer minecarts from motion and collisions until main resolves the transfer,
 * without changing save or removal visibility.
 */
@Mixin(AbstractMinecart.class)
public abstract class AbstractMinecartPortalFreezeMixin {

    // Pending sources stay indexed until main resolves them; exclude both the cart and its passengers.
    @WrapMethod(method = "canCollideWith")
    private boolean fabrolia$skipPortalReservedCollision(Entity other, Operation<Boolean> original) {
        Entity self = (Entity) (Object) this;
        if (NetherPortalTransfers.isSourceMutationBlocked(self)
                || NetherPortalTransfers.isSourceMutationBlocked(other)
                || NetherPortalTransfers.isSourceMutationBlocked(self.getRootVehicle())
                || NetherPortalTransfers.isSourceMutationBlocked(other.getRootVehicle())) {
            return false;
        }
        return original.call(other);
    }

    @WrapMethod(method = "isPushable")
    private boolean fabrolia$notPushableWhilePortalReserved(Operation<Boolean> original) {
        Entity self = (Entity) (Object) this;
        return !NetherPortalTransfers.isSourceMutationBlocked(self)
                && !NetherPortalTransfers.isSourceMutationBlocked(self.getRootVehicle())
                && original.call();
    }

    // AbstractMinecart overrides push without calling Entity.push, so the superclass guard alone is not enough.
    @WrapMethod(method = "push(Lnet/minecraft/world/entity/Entity;)V")
    private void fabrolia$skipPortalReservedCartPush(Entity other, Operation<Void> original) {
        Entity self = (Entity) (Object) this;
        if (NetherPortalTransfers.isSourceMutationBlocked(self)
                || NetherPortalTransfers.isSourceMutationBlocked(other)
                || NetherPortalTransfers.isSourceMutationBlocked(self.getRootVehicle())
                || NetherPortalTransfers.isSourceMutationBlocked(other.getRootVehicle())) {
            return;
        }
        original.call(other);
    }

    @WrapOperation(
            method = "tick",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/vehicle/minecart/MinecartBehavior;tick()V"))
    private void fabrolia$skipMoveWhilePortalPending(MinecartBehavior behavior, Operation<Void> original) {
        // Both checks are needed: main can finish the drain and clear portalPending before this worker
        // reaches this call, whereas hasDepartedThisTick stays set on this thread for the rest of the tick.
        if (NetherPortalTransfers.hasDepartedThisTick(this)) {
            return;
        }
        if (((Object) this) instanceof ParallelProcessor.TickGuard tg && tg.fabrolia$isPortalPending()) {
            return;
        }
        original.call(behavior);
    }

    /** Lava after the portal in the same tick: the cart has already departed. */
    @WrapWithCondition(method = "tick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/vehicle/minecart/AbstractMinecart;lavaIgnite()V"))
    private boolean fabrolia$departedCartDoesNotCatchFire(AbstractMinecart cart) {
        return !NetherPortalTransfers.hasDepartedThisTick(cart)
                && !(cart instanceof ParallelProcessor.TickGuard guard && guard.fabrolia$isPortalPending());
    }
}
