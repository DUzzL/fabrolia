package com.axalotl.fabrolia.fabric.gametest;

import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.GlobalPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.behavior.PoiCompetitorScan;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.sensing.NearestLivingEntitySensor;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.npc.villager.VillagerProfession;
import net.minecraft.world.level.block.Blocks;

import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;

public final class PoiCompetitorGameTest {
    @GameTest
    public void aRivalAppendedToTheNearestListTakesTheJobSite(GameTestHelper test) {
        checkRival(test, false, List::add);
    }

    @GameTest
    public void aRivalReplacingANeighborTakesTheJobSite(GameTestHelper test) {
        checkRival(test, false, (neighbors, rival) -> neighbors.set(0, rival));
    }

    @GameTest
    public void aSubListEditOfTheSensorMemoryTakesTheJobSite(GameTestHelper test) {
        checkRival(test, true, (neighbors, rival) -> neighbors.subList(0, 1).set(0, rival));
    }

    @GameTest
    public void replacingTheBrainDoesNotRetainItsNearestList(GameTestHelper test) throws IllegalAccessException {
        var level = test.getLevel();
        var workstation = new BlockPos(1, 1, 1);
        test.setBlock(workstation, Blocks.COMPOSTER);
        Villager subject = test.spawnWithNoFreeWill(EntityTypes.VILLAGER, 1, 2, 1);
        var cow = test.spawnWithNoFreeWill(EntityTypes.COW, 2, 2, 1);
        var oldNeighbors = sense(test, subject);
        test.assertTrue(oldNeighbors.contains(cow), "the real sensor must see the bystander");
        subject.getBrain().setMemory(MemoryModuleType.JOB_SITE,
                GlobalPos.of(level.dimension(), test.absolutePos(workstation)));
        test.assertTrue(PoiCompetitorScan.create().tryStart(level, subject, level.getGameTime()),
                "the competitor scan must see both memories");

        cow.discard();
        subject.getBrain().eraseMemory(MemoryModuleType.NEAREST_LIVING_ENTITIES);
        subject.getBrain().eraseMemory(MemoryModuleType.JOB_SITE);
        subject.refreshBrain(level);
        // Check direct retention by the mod's villager attachment without requesting a collection.
        for (var attachment : Villager.class.getDeclaredFields()) {
            if (Modifier.isStatic(attachment.getModifiers())
                    || !attachment.getType().getPackageName().startsWith("com.axalotl.fabrolia.")) continue;
            attachment.setAccessible(true);
            Object state = attachment.get(subject);
            if (state == null) continue;
            for (var member : state.getClass().getDeclaredFields()) {
                if (Modifier.isStatic(member.getModifiers()) || !List.class.isAssignableFrom(member.getType())) continue;
                member.setAccessible(true);
                test.assertTrue(member.get(state) != oldNeighbors,
                        "villager still retains the old nearest list after brain replacement");
            }
        }
        test.succeed();
    }

    private static void checkRival(GameTestHelper test, boolean useSensor, BiConsumer<List<LivingEntity>, Villager> edit) {
        var level = test.getLevel();
        var workstation = new BlockPos(1, 1, 1);
        test.setBlock(workstation, Blocks.COMPOSTER);
        GlobalPos site = GlobalPos.of(level.dimension(), test.absolutePos(workstation));
        test.assertTrue(level.getPoiManager().getType(site.pos()).isPresent(), "the composter must be a registered POI");

        Villager subject = test.spawnWithNoFreeWill(EntityTypes.VILLAGER, 1, 2, 1);
        var cow = test.spawnWithNoFreeWill(EntityTypes.COW, 1, 2, 2);
        List<LivingEntity> neighbors;
        if (useSensor) {
            neighbors = sense(test, subject);
            test.assertTrue(neighbors.contains(cow), "the real sensor must see the bystander");
        } else {
            neighbors = new ArrayList<>(List.of(cow));
            subject.getBrain().setMemory(MemoryModuleType.NEAREST_LIVING_ENTITIES, neighbors);
        }
        Villager rival = test.spawnWithNoFreeWill(EntityTypes.VILLAGER, 2, 2, 1);
        for (Villager villager : List.of(subject, rival)) {
            villager.setVillagerData(villager.getVillagerData().withProfession(level.registryAccess(), VillagerProfession.FARMER));
            villager.getBrain().setMemory(MemoryModuleType.JOB_SITE, site);
        }
        subject.setVillagerXp(1);
        rival.setVillagerXp(10);

        var scan = PoiCompetitorScan.create();
        long time = level.getGameTime();
        test.assertTrue(scan.tryStart(level, subject, time), "the initial rival scan must run");
        scan.tickOrStop(level, subject, time);
        test.assertTrue(subject.getBrain().hasMemoryValue(MemoryModuleType.JOB_SITE), "no rival was in the list");

        edit.accept(neighbors, rival);
        test.assertTrue(scan.tryStart(level, subject, time), "the second rival scan must run");
        test.assertFalse(subject.getBrain().hasMemoryValue(MemoryModuleType.JOB_SITE),
                "the villager with less XP must lose when an existing rival joins the nearest list");
        test.assertTrue(rival.getBrain().hasMemoryValue(MemoryModuleType.JOB_SITE), "the winner must keep the job site");
        test.succeed();
    }

    private static List<LivingEntity> sense(GameTestHelper test, Villager subject) {
        var sensor = new NearestLivingEntitySensor<Villager>();
        for (int i = 0; i < 40 && !subject.getBrain().hasMemoryValue(MemoryModuleType.NEAREST_LIVING_ENTITIES); i++) {
            sensor.tick(test.getLevel(), subject);
        }
        return subject.getBrain().getMemory(MemoryModuleType.NEAREST_LIVING_ENTITIES).orElseThrow();
    }
}
