package com.axalotl.fabrolia.common.regions.crowd;

import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.TamableAnimal;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.animal.bee.Bee;
import net.minecraft.world.entity.animal.dolphin.Dolphin;
import net.minecraft.world.entity.animal.equine.SkeletonHorse;
import net.minecraft.world.entity.animal.fish.Pufferfish;
import net.minecraft.world.entity.animal.frog.Frog;
import net.minecraft.world.entity.animal.happyghast.HappyGhast;
import net.minecraft.world.entity.animal.turtle.Turtle;
import net.minecraft.world.entity.npc.wanderingtrader.WanderingTrader;

/** Passive state that needs an ordinary owner visit, after the generic ride/leash/lifecycle checks. */
public final class CrowdPassive {
    // Group membership can straddle an island boundary. The two vanilla graphs are
    // independent. Take these only around selection and link bookkeeping, never
    // across a stop, navigation, lifecycle callback or chunk load.
    public static final Object SCHOOL_MEMBERSHIP = new Object();
    public static final Object CARAVAN_MEMBERSHIP = new Object();

    private CrowdPassive() {}

    public static boolean requiresOwner(Mob mob) {
        // A live mating pair shares eligibility, brain memories, player rewards and offspring.
        if (mob instanceof Animal animal && animal.isInLove()) return true;
        // Following, trying to reach a bed and perching depend on a real owner's live state.
        if (mob instanceof TamableAnimal pet && pet.getOwnerReference() != null && !pet.isOrderedToSit()) return true;
        return switch (mob) {
            case Bee bee -> bee.hasHive() || bee.hasNectar();
            case Dolphin dolphin -> dolphin.gotFish();
            case Frog frog -> frog.getBrain().hasMemoryValue(MemoryModuleType.IS_PREGNANT);
            case HappyGhast ghast -> ghast.isLeashHolder() || ghast.isOnStillTimeout()
                    || !ghast.getItemBySlot(EquipmentSlot.BODY).isEmpty();
            case Pufferfish fish -> fish.getPuffState() != 0;
            case SkeletonHorse horse -> horse.isTrap();
            case Turtle turtle -> turtle.hasEgg();
            case WanderingTrader trader -> trader.isTrading() || trader.isUsingItem() || trader.getDespawnDelay() == 1;
            default -> false;
        };
    }
}
