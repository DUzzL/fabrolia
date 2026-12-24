package com.axalotl.fabrolia.fabric.gametest;

import com.axalotl.fabrolia.common.regions.RegionWorkerThread;
import com.axalotl.fabrolia.common.regions.crowd.CrowdPhase;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.util.Continuation;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiTypes;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.level.entity.Visibility;
import net.minecraft.world.phys.AABB;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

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

    @GameTest
    public void crowdClassQueryUsesMasksWithoutChangingHits(GameTestHelper test) throws Exception {
        var origin = test.absolutePos(new BlockPos(2, 3, 2)).above(48);
        // Section-local positions; the detached section never enters the level.
        double x = (origin.getX() & ~15) + 2, y = origin.getY(), z = (origin.getZ() & ~15) + 2;
        var section = new EntitySection<>(Entity.class, Visibility.HIDDEN);
        var cut = new Entity[96];
        var near = new ArrayList<Entity>();
        for (int i = 0; i < cut.length; i++) {
            var villager = EntityTypes.VILLAGER.create(test.getLevel(), EntitySpawnReason.COMMAND);
            boolean hit = i % 3 == 0;
            villager.snapTo(hit ? x : x + 11, y, hit ? z : z + 11, 0, 0);
            section.add(villager);
            cut[i] = villager;
            if (hit) near.add(villager);
        }
        var area = new AABB(x - 1, y, z - 1, x + 1, y + 1, z + 1);
        var living = EntityTypeTest.<Entity, LivingEntity>forClass(LivingEntity.class);
        var casts = new ArrayList<Entity>();
        var custom = new EntityTypeTest<Entity, LivingEntity>() {
            @Override public LivingEntity tryCast(Entity entity) {
                casts.add(entity);
                return living.tryCast(entity);
            }
            @Override public Class<? extends Entity> getBaseClass() { return living.getBaseClass(); }
        };
        List<Entity> plain = new ArrayList<>(), tested = new ArrayList<>(), aborted = new ArrayList<>(), moved = new ArrayList<>();
        var entrant = cut[70];
        var home = entrant.getBoundingBox();

        var job = new FutureTask<Void>(() -> {
            var worker = (RegionWorkerThread) Thread.currentThread();
            new CrowdPhase().run(cut, 0, cut.length, (body, action) -> {
                var previous = worker.crowdBody;
                worker.crowdBody = body;
                try {
                    action.run();
                } finally {
                    worker.crowdBody = previous;
                }
            }, body -> {
                if (body.index() != 0) return;
                section.getEntities(living, area, entity -> {
                    plain.add(entity);
                    return Continuation.CONTINUE;
                });
                section.getEntities(custom, area, entity -> {
                    tested.add(entity);
                    return Continuation.CONTINUE;
                });
                section.getEntities(living, area, entity -> {
                    aborted.add(entity);
                    return Continuation.ABORT;
                });
                section.getEntities(living, area, entity -> {
                    if (moved.isEmpty()) entrant.setBoundingBox(near.getFirst().getBoundingBox());
                    moved.add(entity);
                    return Continuation.CONTINUE;
                });
                entrant.setBoundingBox(home);
            }, (window, generation, count) -> window.drainAsCoordinator());
            return null;
        });
        int before = maskedSections();
        var constructor = RegionWorkerThread.class.getDeclaredConstructor(Runnable.class, String.class);
        constructor.setAccessible(true);
        var thread = constructor.newInstance(job, "crowd-query-gametest");
        thread.setDaemon(true);
        thread.start();
        try {
            job.get(5, TimeUnit.SECONDS);
        } finally {
            job.cancel(true);
        }

        test.assertTrue(maskedSections() > before, "class query never reached the section masks");
        test.assertTrue(plain.equals(near), "class query changed hits or their order");
        test.assertTrue(tested.equals(near) && casts.equals(List.of(cut)), "custom type test did not see every entity");
        test.assertTrue(aborted.equals(near.subList(0, 1)), "query continued after an abort");
        var withEntrant = new ArrayList<>(near);
        withEntrant.add(24, entrant); // After ordinals 0, 3, ... 69.
        test.assertTrue(moved.equals(withEntrant), "a move inside the callback was missed or reordered");
        test.succeed();
    }

    private static int maskedSections() {
        var count = Pattern.compile("masked sections=(\\d+)").matcher(CrowdPhase.statistics());
        if (!count.find()) throw new IllegalStateException("crowd statistics no longer report masked sections");
        return Integer.parseInt(count.group(1));
    }
}
