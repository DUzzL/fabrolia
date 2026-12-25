package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.regions.crowd.CrowdPhase;
import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import com.google.common.collect.ImmutableList;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.GlobalPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.memory.MemoryMap;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.npc.villager.VillagerData;
import net.minecraft.world.entity.npc.villager.VillagerProfession;
import net.minecraft.world.entity.npc.villager.VillagerType;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

@org.junit.jupiter.api.parallel.Isolated
class CrowdPartnerTest {
    private boolean previousTrade;

    @org.junit.jupiter.api.BeforeEach
    void vanillaBehavior() throws Exception {
        var rules = CrowdPhase.PairRules.class;
        previousTrade = (boolean) TestUnsafe.get(rules, null, "nativeTrade");
        TestUnsafe.set(rules, null, "nativeTrade", true);
    }

    @org.junit.jupiter.api.AfterEach
    void restoreRules() throws Exception {
        TestUnsafe.set(CrowdPhase.PairRules.class, null, "nativeTrade", previousTrade);
    }
    private static final CrowdPhase.Scope SCOPE = (body, action) -> {
        var worker = (RegionWorkerThread) Thread.currentThread();
        var previous = worker.crowdBody;
        worker.crowdBody = body;
        try { action.run(); } finally { worker.crowdBody = previous; }
    };
    private static final CrowdPhase.Execution EXECUTE = (window, generation, count) -> window.drainAsCoordinator();

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static final class Memories extends Brain<Villager> {
        Memories() {
            super(List.of(MemoryModuleType.INTERACTION_TARGET, MemoryModuleType.BREED_TARGET,
                    MemoryModuleType.SECONDARY_JOB_SITE), List.of(), List.of(), MemoryMap.EMPTY, RandomSource.create(1L));
        }
    }

    private static final class Farmer extends Villager {
        private Farmer() {
            super(EntityTypes.VILLAGER, null);
        }

        @Override
        public VillagerData getVillagerData() {
            return new VillagerData(BuiltInRegistries.VILLAGER_TYPE.getOrThrow(VillagerType.PLAINS),
                    BuiltInRegistries.VILLAGER_PROFESSION.getOrThrow(VillagerProfession.FARMER), 1);
        }
    }

    /** Villagers three blocks apart: the first one's partner is no ordinary contact. */
    private static Villager[] villagers() throws Exception {
        var cut = new Villager[CrowdPhase.MIN_BODIES];
        for (int i = 0; i < cut.length; i++) {
            var villager = TestUnsafe.allocate(Villager.class);
            moveTo(villager, i * 3);
            TestUnsafe.set(Entity.class, villager, "passengers", ImmutableList.of());
            TestUnsafe.set(Entity.class, villager, "type", EntityTypes.VILLAGER);
            TestUnsafe.set(Entity.class, villager, "id", i + 1);
            TestUnsafe.set(LivingEntity.class, villager, "brain", new Memories());
            cut[i] = villager;
        }
        cut[0].getBrain().setMemory(MemoryModuleType.INTERACTION_TARGET, cut[1]);
        return cut;
    }

    private static void moveTo(Villager villager, double x) {
        TestUnsafe.setUnchecked(Entity.class, villager, "position", new Vec3(x, 64, 0));
        TestUnsafe.setUnchecked(Entity.class, villager, "bb", EntityTypes.VILLAGER.getDimensions().makeBoundingBox(x, 64, 0));
    }

    private static Consumer<CrowdPhase.Body> firstBody(Runnable action) {
        return body -> {
            if (body.index() == 0) action.run();
        };
    }

    private static void onWorker(Runnable action) throws Exception {
        var job = new FutureTask<Void>(action, null);
        var thread = new RegionWorkerThread(job, "crowd-partner-test");
        thread.setDaemon(true);
        thread.start();
        try { job.get(5, TimeUnit.SECONDS); } finally { job.cancel(true); }
    }

    @Test
    void aPairIsForOneTargetAndEndsWithItsEffect() throws Exception {
        var cut = villagers();
        var source = cut[0];
        var partner = cut[1];
        var stranger = cut[2];
        var visitor = villagers()[0];
        onWorker(() -> new CrowdPhase().run(cut, 0, cut.length, SCOPE, firstBody(() -> {
            assertFalse(CrowdPhase.ownsPair(partner));
            assertFalse(CrowdPhase.beginPair(partner, source, false), "only for the ticking body");
            assertTrue(CrowdPhase.beginPair(source, partner, false));
            assertTrue(CrowdPhase.ownsPair(partner));
            assertFalse(CrowdPhase.ownsPair(stranger));
            assertFalse(CrowdPhase.beginPair(source, stranger, false), "one at a time");
            // A peer's or its own escape in the middle must not split the trade.
            CrowdPhase.runInvalidatingContactPlan(() -> {});
            assertTrue(CrowdPhase.ownsPair(partner));
            CrowdPhase.endPair();
            assertFalse(CrowdPhase.ownsPair(partner));
            assertTrue(CrowdPhase.beginPair(source, stranger, false), "a target chosen this tick needs no declaration");
            CrowdPhase.endPair();
            assertTrue(CrowdPhase.beginPair(source, visitor, false), "nobody else ticks a villager outside the window");
            CrowdPhase.endPair();
            CrowdPhase.PairRules.observeTargets(List.of("net.minecraft.world.entity.npc.villager.Villager"),
                    "example.mod.mixin.VillagerMixin");
            assertTrue(CrowdPhase.beginPair(source, partner, false));
            CrowdPhase.endPair();
            CrowdPhase.PairRules.observeTargets(List.of("net.minecraft.world.entity.ai.behavior.TradeWithVillager"),
                    "example.mod.mixin.TradeMixin");
            assertFalse(CrowdPhase.beginPair(source, partner, false), "a mod's trade needs a stop");
            assertTrue(CrowdPhase.beginPair(source, partner, true), "it does not touch breeding");
            CrowdPhase.endPair();
        }), EXECUTE));
    }

    @Test
    void aRunningVillagerCannotBePairedAndAPairedOneCannotRun() throws Exception {
        var cut = villagers();
        cut[0].getBrain().eraseMemory(MemoryModuleType.INTERACTION_TARGET);
        var running = new CountDownLatch(1);
        var refused = new CountDownLatch(1);
        var claimed = new CountDownLatch(1);
        var ended = new AtomicBoolean();
        var late = new AtomicBoolean();
        onWorker(() -> new CrowdPhase().run(cut, 0, cut.length, SCOPE, body -> {
            try {
                switch (body.index()) {
                    case 0 -> {
                        assertTrue(running.await(5, TimeUnit.SECONDS));
                        assertFalse(CrowdPhase.beginPair(cut[0], cut[1], false), "its body is on another carrier");
                        // 1 and 2 are far apart: only the claim can hold 2 back.
                        assertTrue(CrowdPhase.beginPair(cut[0], cut[2], false));
                        refused.countDown();
                        claimed.await(100, TimeUnit.MILLISECONDS);
                        ended.set(true);
                        CrowdPhase.endPair();
                    }
                    case 1 -> {
                        running.countDown();
                        assertTrue(refused.await(5, TimeUnit.SECONDS));
                    }
                    case 2 -> {
                        claimed.countDown();
                        late.set(ended.get());
                    }
                    default -> { }
                }
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }, (window, generation, count) -> {
            var helper = new RegionWorkerThread(() -> window.helpUntilClosed(generation), "crowd-pair-helper");
            helper.setDaemon(true);
            helper.start();
            window.drainAsCoordinator();
        }));
        assertTrue(late.get(), "the target ran in the middle of the pair effect");
    }

    /** Holds the first body open and reports whether a helper could run the other one meanwhile. */
    private static boolean runsAlongsideFirst(Entity[] cut, int other) throws Exception {
        var started = new CountDownLatch(1);
        var ran = new CountDownLatch(1);
        var overlapped = new AtomicBoolean();
        onWorker(() -> new CrowdPhase().run(cut, 0, cut.length, SCOPE, body -> {
            if (body.index() == other) {
                ran.countDown();
            } else if (body.index() == 0) {
                started.countDown();
                try {
                    overlapped.set(ran.await(150, TimeUnit.MILLISECONDS));
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }
        }, (window, generation, count) -> {
            var helper = new RegionWorkerThread(() -> {
                try {
                    if (started.await(5, TimeUnit.SECONDS)) window.helpUntilClosed(generation);
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }, "crowd-partner-helper");
            helper.setDaemon(true);
            helper.start();
            window.drainAsCoordinator();
        }));
        return overlapped.get();
    }

    private static <T extends Entity> T stand(Class<T> type, net.minecraft.world.entity.EntityType<?> kind, double x) throws Exception {
        T entity = TestUnsafe.allocate(type);
        TestUnsafe.set(Entity.class, entity, "passengers", ImmutableList.of());
        TestUnsafe.set(Entity.class, entity, "type", kind);
        TestUnsafe.setUnchecked(Entity.class, entity, "position", new Vec3(x, 64, 0));
        TestUnsafe.setUnchecked(Entity.class, entity, "bb", kind.getDimensions().makeBoundingBox(x, 64, 0));
        return entity;
    }

    @Test
    void bodiesWaitOnlyForThoseTheyCanTouch() throws Exception {
        var cut = villagers();
        cut[0].getBrain().eraseMemory(MemoryModuleType.INTERACTION_TARGET); // A declared partner always waits.
        moveTo(cut[1], 1.3);
        assertFalse(runsAlongsideFirst(cut, 1), "they can push each other");
        moveTo(cut[1], 1.4);
        assertTrue(runsAlongsideFirst(cut, 1), "a push on somebody between them needs no order");

        Entity[] mixed = java.util.Arrays.copyOf(cut, cut.length, Entity[].class);
        mixed[63] = stand(net.minecraft.world.entity.animal.cow.Cow.class, EntityTypes.COW, 300);
        moveTo(cut[1], 1.6);
        assertFalse(runsAlongsideFirst(mixed, 1), "a wider peaceful body widens the plan");

        mixed[63] = stand(net.minecraft.world.entity.animal.golem.IronGolem.class, EntityTypes.IRON_GOLEM, 300);
        assertTrue(runsAlongsideFirst(mixed, 1), "a distant golem changes nothing here");
        mixed[1] = stand(net.minecraft.world.entity.animal.golem.IronGolem.class, EntityTypes.IRON_GOLEM, 3.9);
        assertFalse(runsAlongsideFirst(mixed, 1), "a golem waits for everyone within its combat reach");
    }

    @Test
    void breedingPairsAndFarmersAtOneCropKeepListOrder() throws Exception {
        var cut = villagers();
        cut[0].getBrain().eraseMemory(MemoryModuleType.INTERACTION_TARGET);
        moveTo(cut[1], 2.2);
        assertTrue(runsAlongsideFirst(cut, 1));
        cut[1].getBrain().setMemory(MemoryModuleType.BREED_TARGET, cut[0]);
        assertFalse(runsAlongsideFirst(cut, 1), "the first of the pair gives birth");
        cut[1].getBrain().eraseMemory(MemoryModuleType.BREED_TARGET);
        for (int i = 0; i < 2; i++) {
            cut[i] = stand(Farmer.class, EntityTypes.VILLAGER, 2.2 * i);
            TestUnsafe.set(Entity.class, cut[i], "id", i + 1);
            TestUnsafe.set(LivingEntity.class, cut[i], "brain", new Memories());
        }
        assertTrue(runsAlongsideFirst(cut, 1), "no farmland around");
        var farmland = List.of(GlobalPos.of(Level.OVERWORLD, BlockPos.ZERO));
        for (int i = 0; i < 2; i++) cut[i].getBrain().setMemory(MemoryModuleType.SECONDARY_JOB_SITE, farmland);
        assertFalse(runsAlongsideFirst(cut, 1), "the first of two farmers harvests the crop between them");
    }

    @Test
    void anOversizedNeighbourWidensThePlanInsteadOfOverflowingIt() throws Exception {
        var cut = villagers();
        moveTo(cut[63], 300);
        Entity[] mixed = java.util.Arrays.copyOf(cut, cut.length, Entity[].class);
        var giant = stand(net.minecraft.world.entity.monster.zombie.Zombie.class, EntityTypes.ZOMBIE, 90);
        TestUnsafe.setUnchecked(Entity.class, giant, "bb", new net.minecraft.world.phys.AABB(80, 64, -10, 100, 90, 10));
        mixed[40] = giant;
        assertTrue(runsAlongsideFirst(mixed, 63));
    }

    @Test
    void pushesFromBodiesThatRunTogetherApplyInListOrder() throws Exception {
        var cut = villagers();
        cut[0].getBrain().eraseMemory(MemoryModuleType.INTERACTION_TARGET);
        // 0, 1 and 3 are two blocks apart and all push 2, which stands between them.
        moveTo(cut[1], 2);
        moveTo(cut[2], 1);
        moveTo(cut[3], 1);
        for (var villager : cut) TestUnsafe.setUnchecked(Entity.class, villager, "deltaMovement", Vec3.ZERO);
        var visitor = villagers()[0];
        TestUnsafe.setUnchecked(Entity.class, visitor, "deltaMovement", Vec3.ZERO);
        double big = 0x1.0p60;
        onWorker(() -> new CrowdPhase().run(cut, 0, cut.length, SCOPE, body -> {
            switch (body.index()) {
                case 0 -> {
                    // Late in list order first: the rounding tells the two orders apart.
                    assertFalse(CrowdPhase.deferPush(cut[0], 9, 9, 9), "a body moves itself directly");
                    assertTrue(CrowdPhase.deferPush(cut[2], 1, 0, big));
                    assertTrue(CrowdPhase.deferPush(cut[2], 0, 0, 1));
                }
                case 1 -> assertTrue(CrowdPhase.deferPush(cut[2], 1, 0, -big));
                case 2 -> {
                    assertEquals(new Vec3(2, 0, ((0 + big) + 1) - big), cut[2].getDeltaMovement());
                    cut[2].setDeltaMovement(new Vec3(5, 0, 0));
                }
                case 3 -> {
                    assertTrue(CrowdPhase.deferPush(cut[2], 1, 0, 0));
                    assertEquals(new Vec3(5, 0, 0), cut[2].getDeltaMovement(), "nobody may read it half applied");
                    CrowdPhase.runOnCoordinator(() -> assertFalse(CrowdPhase.deferPush(cut[2], 1, 0, 0)));
                }
                case 4, 5 -> {
                    assertTrue(CrowdPhase.pushIsOrdered(cut[body.index()], visitor), "it ticks outside this window");
                    assertTrue(CrowdPhase.deferPush(visitor, 0, 0, body.index() == 4 ? big : 1));
                    assertEquals(Vec3.ZERO, visitor.getDeltaMovement());
                }
                default -> { }
            }
        }, EXECUTE));
        assertEquals(new Vec3(0, 0, big + 1), visitor.getDeltaMovement());
        assertEquals(new Vec3(6, 0, 0), cut[2].getDeltaMovement(), "a push after its turn lasts until the next tick");
    }
}
