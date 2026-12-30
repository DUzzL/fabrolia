package com.axalotl.fabrolia.common.regions;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.GlobalPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.MemorySlot;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class MobMemoriesTest {
    @Test
    void releasingAClaimAndExpiringAMemoryCannotChangeAnotherVillagersScan() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var job = MemorySlot.<GlobalPos>create();
        var sleep = MemorySlot.<Long>create();
        var slots = new MobMemories.Slots();
        Map<MemoryModuleType<?>, MemorySlot<?>> live = Map.of(
                MemoryModuleType.JOB_SITE, job, MemoryModuleType.LAST_SLEPT, sleep);
        var site = GlobalPos.of(Level.OVERWORLD, BlockPos.ZERO);
        job.set(site);
        sleep.set(100L, 1);
        slots.publish(live);
        job.clear();
        sleep.tick();
        assertEquals(site, slots.read(MemoryModuleType.JOB_SITE).value());
        assertEquals(1, slots.read(MemoryModuleType.LAST_SLEPT).timeToLive());

        slots.clear();
        slots.publish(live);
        job.set(site);
        assertFalse(slots.read(MemoryModuleType.JOB_SITE).hasValue());
        assertEquals(0, slots.read(MemoryModuleType.LAST_SLEPT).timeToLive());
    }
}
