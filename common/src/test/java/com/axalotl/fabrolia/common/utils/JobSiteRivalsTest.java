package com.axalotl.fabrolia.common.utils;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.GlobalPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.MemorySlot;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Whatever happens to job sites and to the known villagers: the answer is the one of a fresh comparison. */
class JobSiteRivalsTest {

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void answersLikeAFreshComparison() throws Exception {
        Random random = new Random(264);
        List<LivingEntity> all = new ArrayList<>();
        List<JobSiteRivals> rivals = new ArrayList<>();
        List<List<LivingEntity>> nearby = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            all.add(villager());
            rivals.add(new JobSiteRivals());
            nearby.add(List.of());
        }
        int found = 0, none = 0;
        for (int round = 0; round < 20_000; round++) {
            int i = random.nextInt(all.size());
            switch (random.nextInt(12)) {
                case 0 -> nearby.set(i, all.stream().filter(v -> random.nextInt(3) > 0).toList());
                case 1 -> all.get(i).getBrain().eraseMemory(MemoryModuleType.JOB_SITE);
                case 2 -> {
                    all.get(i).getBrain().setMemory(MemoryModuleType.JOB_SITE, GlobalPos.of(Level.OVERWORLD, new BlockPos(random.nextInt(40), 0, 0)));
                    JobSiteRivals.siteGiven();
                }
                default -> { }
            }
            GlobalPos site = all.get(i).getBrain().getMemory(MemoryModuleType.JOB_SITE).orElse(null);
            if (site == null) continue;
            boolean expected = nearby.get(i).stream().anyMatch(v -> v != all.get(i)
                    && site.equals(v.getBrain().getMemory(MemoryModuleType.JOB_SITE).orElse(null)));
            assertEquals(expected, rivals.get(i).possible((Villager) all.get(i), site, nearby.get(i)), "round " + round);
            if (expected) found++; else none++;
        }
        assertEquals(true, found > 500 && none > 500, found + " / " + none);
    }

    @SuppressWarnings("unchecked")
    private static Villager villager() throws Exception {
        Field theUnsafe = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        theUnsafe.setAccessible(true);
        Villager villager = (Villager) ((sun.misc.Unsafe) theUnsafe.get(null)).allocateInstance(Villager.class);
        Brain<Villager> brain = new Brain<>();
        Field memories = Brain.class.getDeclaredField("memories");
        memories.setAccessible(true);
        ((Map<MemoryModuleType<?>, MemorySlot<?>>) memories.get(brain)).put(MemoryModuleType.JOB_SITE, MemorySlot.create());
        Field field = LivingEntity.class.getDeclaredField("brain");
        field.setAccessible(true);
        field.set(villager, brain);
        return villager;
    }
}
