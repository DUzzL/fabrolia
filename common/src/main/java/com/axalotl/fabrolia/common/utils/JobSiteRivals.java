package com.axalotl.fabrolia.common.utils;

import net.minecraft.core.GlobalPos;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.npc.villager.Villager;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Every villager compares its job site with those of all villagers around it, every tick. As long as it knows the same
 * villagers and nobody got a job site, the answer stays: nobody else has this one.
 */
public final class JobSiteRivals {

    /** Implemented on Villager. */
    public interface Holder {
        JobSiteRivals fabrolia$jobSiteRivals();
    }

    private static final AtomicInteger GIVEN = new AtomicInteger();

    private List<LivingEntity> known;
    private int given;

    /** After any brain got a job site. */
    public static void siteGiven() {
        GIVEN.incrementAndGet();
    }

    public boolean possible(Villager self, GlobalPos site, List<LivingEntity> nearby) {
        int now = GIVEN.get();
        if (nearby == known && given == now) return false;
        for (LivingEntity entity : nearby) {
            if (entity == self || !(entity instanceof Villager)) continue;
            Optional<GlobalPos> other = entity.getBrain().getMemoryInternal(MemoryModuleType.JOB_SITE);
            if (other == null || other.isPresent() && site.equals(other.get())) return true;
        }
        known = nearby;
        given = now;
        return false;
    }
}
