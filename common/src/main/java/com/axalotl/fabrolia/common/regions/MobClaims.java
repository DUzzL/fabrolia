package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.item.ItemEntity;

/** The checks in the goals precede the postponed call. Neither the item nor the partner is reserved by a read. */
public final class MobClaims {
    private MobClaims() {}

    public static void pickup(Mob actor, ServerLevel level, ItemEntity item, Runnable take) {
        if (!actor.isAlive() || item.isRemoved() || item.hasPickUpDelay()) return;
        var stack = item.getItem();
        if (!stack.isEmpty() && actor.wantsToPickUp(level, stack)) take.run();
    }

    public static void breed(Animal actor, Animal mate, Runnable birth) {
        // canMate is a start condition. A running B → C may finish after A → B reset B's love;
        // only C's love is tested by BreedGoal.canContinueToUse. The reverse B → A still loses.
        if (actor.isAlive() && mate.isAlive() && mate.isInLove()
                && !mate.isPanicking() && actor.distanceToSqr(mate) < 9.0) birth.run();
    }
}
