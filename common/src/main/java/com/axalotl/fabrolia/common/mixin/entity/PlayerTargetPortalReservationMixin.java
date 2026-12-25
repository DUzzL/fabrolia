package com.axalotl.fabrolia.common.mixin.entity;

import com.axalotl.fabrolia.common.regions.NetherPortalTransfers;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;

/** Ignore player interact, attack, and touch against portal-pending entities that have logically left the level. */
@Mixin(Player.class)
public abstract class PlayerTargetPortalReservationMixin {
    @WrapMethod(method = "interactOn")
    private InteractionResult fabrolia$departedTargetIsGone(Entity entity, InteractionHand hand, Vec3 location,
                                                            Operation<InteractionResult> original) {
        if (NetherPortalTransfers.isSourceMutationBlocked(entity)) return InteractionResult.PASS;
        return original.call(entity, hand, location);
    }

    @WrapMethod(method = "attack")
    private void fabrolia$departedVictimIsGone(Entity entity, Operation<Void> original) {
        if (NetherPortalTransfers.isSourceMutationBlocked(entity)) return;
        original.call(entity);
    }

    /** What a player walks into: an arrow or trident to pick up, a slime, an entity of a mod. */
    @WrapMethod(method = "touch")
    private void fabrolia$departedEntityIsNotTouched(Entity entity, Operation<Void> original) {
        if (NetherPortalTransfers.isSourceMutationBlocked(entity)) return;
        original.call(entity);
    }
}
