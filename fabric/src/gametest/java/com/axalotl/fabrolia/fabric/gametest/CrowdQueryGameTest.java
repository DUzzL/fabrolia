package com.axalotl.fabrolia.fabric.gametest;

import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.util.Continuation;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiTypes;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.level.entity.Visibility;
import net.minecraft.world.phys.AABB;

import java.util.ArrayList;
import java.util.List;

public final class CrowdQueryGameTest {
    @GameTest
    public void workstationAppearingBeforeTraversal(GameTestHelper test) {
        var manager = test.getLevel().getPoiManager();
        var pos = test.absolutePos(new BlockPos(2, 3, 2)).above(48);
        var job = PoiTypes.forState(Blocks.COMPOSTER.defaultBlockState()).orElseThrow();
        for (int i = 0; i < 2; i++) {
            test.assertTrue(manager.getInSquare(job::equals, pos, 0, PoiManager.Occupancy.ANY)
                    .noneMatch(record -> pos.equals(record.getPos())), "fixture already contains a workstation");
        }
        var stream = manager.getInSquare(job::equals, pos, 0, PoiManager.Occupancy.HAS_SPACE);
        manager.add(pos, job);
        try (stream) {
            test.assertTrue(stream.anyMatch(record -> pos.equals(record.getPos())), "new POI missed by lazy query");
            test.assertTrue(manager.take(job::equals, (type, key) -> key.equals(pos), pos, 0).isPresent(),
                    "workstation could not be reserved");
            test.assertTrue(manager.getInRange(job::equals, pos, 0, PoiManager.Occupancy.HAS_SPACE).findAny().isEmpty(),
                    "ticket change hidden by a cached result");
        } finally {
            manager.remove(pos);
        }
        test.succeed();
    }

    @GameTest
    public void movingBoatRemainsVisibleAcrossSections(GameTestHelper test) {
        var level = test.getLevel();
        var origin = test.absolutePos(new BlockPos(2, 3, 2)).above(48);
        var villager = EntityTypes.VILLAGER.create(level, EntitySpawnReason.COMMAND);
        var boat = EntityTypes.OAK_BOAT.create(level, EntitySpawnReason.COMMAND);
        double x = origin.getX() + 0.5;
        double z = origin.getZ() + 0.5;
        villager.snapTo(x, origin.getY(), z, 0, 0);
        boat.snapTo(x, origin.getY(), z, 0, 0);
        var area = villager.getBoundingBox();
        test.assertTrue(level.addFreshEntity(villager), "fixture: failed to add villager");
        try {
            test.assertTrue(level.getEntityCollisions(villager, area).isEmpty(), "unexpected initial collider");
            test.assertTrue(level.addFreshEntity(boat), "fixture: failed to add boat");
            test.assertTrue(!level.getEntityCollisions(villager, area).isEmpty(), "new boat was not considered");
            boat.setPos(x, origin.getY() + 18, z);
            test.assertTrue(level.getEntityCollisions(villager, area).isEmpty(), "old boat location still collides");
            test.assertTrue(!level.getEntityCollisions(villager, area.move(0, 18, 0)).isEmpty(),
                    "boat missing in its new section");
        } finally {
            boat.discard();
            villager.discard();
        }
        test.succeed();
    }

    @GameTest
    public void narrowWalkUsesCurrentSectionAndHonorsAbort(GameTestHelper test) {
        var storage = new EntitySectionStorage<>(Villager.class, key -> Visibility.TRACKED);
        var first = storage.getOrCreateSection(SectionPos.asLong(-1, -1, -1));
        var second = storage.getOrCreateSection(SectionPos.asLong(0, -1, -1));
        first.add(EntityTypes.VILLAGER.create(test.getLevel(), EntitySpawnReason.COMMAND));
        second.add(EntityTypes.VILLAGER.create(test.getLevel(), EntitySpawnReason.COMMAND));
        AABB area = new AABB(-1, -7, -7, 1, -5, -5);
        List<EntitySection<Villager>> seen = new ArrayList<>();
        storage.forEachAccessibleNonEmptySection(area, section -> {
            seen.add(section);
            return Continuation.ABORT;
        });
        test.assertTrue(seen.equals(List.of(first)), "abort must precede the second X slice");
        seen.clear();
        storage.forEachAccessibleNonEmptySection(area, section -> {
            seen.add(section);
            second.updateChunkStatus(Visibility.HIDDEN);
            return Continuation.CONTINUE;
        });
        test.assertTrue(seen.equals(List.of(first)), "visibility must be read after the first callback");
        second.updateChunkStatus(Visibility.TICKING);
        seen.clear();
        storage.forEachAccessibleNonEmptySection(area, section -> {
            seen.add(section);
            return Continuation.CONTINUE;
        });
        test.assertTrue(seen.equals(List.of(first, second)), "signed X order changed");
        test.succeed();
    }
}
