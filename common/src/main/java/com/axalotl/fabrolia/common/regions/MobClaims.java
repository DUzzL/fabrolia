package com.axalotl.fabrolia.common.regions;

import net.minecraft.world.entity.animal.Animal;

/** The checks in the goals precede the postponed call. The partner is not reserved by a read. */
public final class MobClaims {
    private MobClaims() {}

    public static void breed(Animal actor, Animal mate, Runnable birth) {
        // canMate is a start condition. A running B → C may finish after A → B reset B's love;
        // only C's love is tested by BreedGoal.canContinueToUse. The reverse B → A still loses.
        if (actor.isAlive() && mate.isAlive() && mate.isInLove()
                && !mate.isPanicking() && actor.distanceToSqr(mate) < 9.0) birth.run();
    }
}
