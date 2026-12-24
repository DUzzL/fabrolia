package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.mixin.timer.VillagerTimerAccessor;
import com.axalotl.fabrolia.common.regions.crowd.CrowdPhase;
import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import com.google.common.collect.ImmutableList;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.RandomSource;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.memory.MemoryMap;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.npc.villager.AbstractVillager;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

@org.junit.jupiter.api.parallel.Isolated
class CrowdPartnerTest {
    private boolean previousTrade, previousClose;

    @org.junit.jupiter.api.BeforeEach
    void vanillaBehavior() throws Exception {
        var rules = CrowdPhase.PairRules.class;
        previousTrade = (boolean) TestUnsafe.get(rules, null, "nativeTrade");
        previousClose = (boolean) TestUnsafe.get(rules, null, "nativeCloseTrade");
        TestUnsafe.set(rules, null, "nativeTrade", true);
        TestUnsafe.set(rules, null, "nativeCloseTrade", true);
    }

    @org.junit.jupiter.api.AfterEach
    void restoreRules() throws Exception {
        TestUnsafe.set(CrowdPhase.PairRules.class, null, "nativeTrade", previousTrade);
        TestUnsafe.set(CrowdPhase.PairRules.class, null, "nativeCloseTrade", previousClose);
    }
    private static final long NOW = 5_000L;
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
            super(List.of(MemoryModuleType.INTERACTION_TARGET), List.of(), List.of(), MemoryMap.EMPTY, RandomSource.create(1L));
        }
    }

    /** Stands in for the applied accessor mixin, over the real private fields. */
    private static final class TimedVillager extends Villager implements VillagerTimerAccessor {
        private TimedVillager() { super(null, null); }

        private long read(String name) { return (long) TestUnsafe.getUnchecked(Villager.class, this, name); }

        private void write(String name, long value) { TestUnsafe.setUnchecked(Villager.class, this, name, value); }

        @Override public long fabrolia$lastRestockGameTime() { return read("lastRestockGameTime"); }

        @Override public void fabrolia$setLastRestockGameTime(long value) { write("lastRestockGameTime", value); }

        @Override public long fabrolia$lastGossipDecayTime() { return read("lastGossipDecayTime"); }

        @Override public void fabrolia$setLastGossipDecayTime(long value) { write("lastGossipDecayTime", value); }

        @Override public long fabrolia$lastGossipTime() { return read("lastGossipTime"); }

        @Override public void fabrolia$setLastGossipTime(long value) { write("lastGossipTime", value); }
    }

    /** Villagers three blocks apart: the first one's partner is outside the two-block local pair. */
    private static TimedVillager[] villagers() throws Exception {
        var cut = new TimedVillager[CrowdPhase.MIN_BODIES];
        for (int i = 0; i < cut.length; i++) {
            var villager = TestUnsafe.allocate(TimedVillager.class);
            moveTo(villager, i * 3);
            TestUnsafe.set(Entity.class, villager, "passengers", ImmutableList.of());
            TestUnsafe.set(Entity.class, villager, "type", EntityTypes.VILLAGER);
            TestUnsafe.set(LivingEntity.class, villager, "brain", new Memories());
            TestUnsafe.set(AbstractVillager.class, villager, "inventory", new SimpleContainer(8));
            cut[i] = villager;
        }
        cut[0].getBrain().setMemory(MemoryModuleType.INTERACTION_TARGET, cut[1]);
        return cut;
    }

    private static void moveTo(Villager villager, double x) {
        TestUnsafe.setUnchecked(Entity.class, villager, "position", new Vec3(x, 64, 0));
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
    void permissionIsForOneTargetAndOneOpeningOnly() throws Exception {
        var cut = villagers();
        var source = cut[0];
        var partner = cut[1];
        var replacement = cut[2];
        onWorker(() -> {
            CrowdPhase phase = new CrowdPhase();
            phase.run(cut, 0, cut.length, SCOPE, firstBody(() -> {
                assertFalse(CrowdPhase.contactIsOrdered(source, partner), "not an ordinary contact");
                assertTrue(CrowdPhase.tradeTickIsOrdered(source, partner, NOW));
                assertTrue(CrowdPhase.pushIsOrdered(source, partner));
                assertFalse(CrowdPhase.pushIsOrdered(partner, source));
                source.getBrain().setMemory(MemoryModuleType.INTERACTION_TARGET, replacement);
                assertFalse(CrowdPhase.tradeTickIsOrdered(source, replacement, NOW));
                assertFalse(CrowdPhase.pushIsOrdered(source, replacement));
                CrowdPhase.runInvalidatingContactPlan(() -> assertFalse(CrowdPhase.pushIsOrdered(source, partner)));
                assertFalse(CrowdPhase.tradeTickIsOrdered(source, partner, NOW));
            }), EXECUTE);
            phase.run(cut, 0, cut.length, SCOPE, firstBody(() -> {
                assertFalse(CrowdPhase.pushIsOrdered(source, partner));
                assertTrue(CrowdPhase.tradeTickIsOrdered(source, replacement, NOW));
            }), EXECUTE);
        });
    }

    @Test
    void closeTradeContinuesOnlyWithoutGossipOrItems() throws Exception {
        var cut = villagers();
        var source = cut[0];
        var partner = cut[1];
        var stranger = cut[2];
        var bread = new ItemStack(new Holder.Direct<>(Items.BREAD,
                DataComponentMap.builder().set(DataComponents.MAX_STACK_SIZE, 64).build()), 1);
        onWorker(() -> new CrowdPhase().run(cut, 0, cut.length, SCOPE, firstBody(() -> {
            moveTo(partner, 2);
            assertFalse(CrowdPhase.tradeTickIsOrdered(source, partner, NOW), "this tick would spread gossip");
            partner.fabrolia$setLastGossipTime(NOW - 1);
            assertFalse(CrowdPhase.gossipReturnsEarly(source, partner, NOW), "not inside a trade");
            CrowdPhase.runTradeTick(source, partner, NOW, () -> {
                assertFalse(CrowdPhase.inExclusive());
                assertTrue(CrowdPhase.gossipReturnsEarly(source, partner, NOW));
                assertFalse(CrowdPhase.gossipReturnsEarly(source, partner, NOW + 1));
            });
            assertFalse(CrowdPhase.gossipReturnsEarly(source, partner, NOW), "trade permission escaped");
            stranger.fabrolia$setLastGossipTime(NOW - 1);
            assertFalse(CrowdPhase.gossipReturnsEarly(source, stranger, NOW), "the stranger's clock is not ordered");
            source.getInventory().getItems().set(7, bread);
            assertFalse(CrowdPhase.tradeTickIsOrdered(source, partner, NOW), "this tick could throw an item");
            moveTo(partner, 3);
            assertTrue(CrowdPhase.tradeTickIsOrdered(source, partner, NOW), "too far away to throw anything");
        }), EXECUTE));
    }

    @Test
    void cooldownMatchesVanillaGossip() throws Exception {
        var cut = villagers();
        var source = cut[0];
        var partner = cut[1];
        long[][] cases = {
                {0, 0, 0}, {0, 0, 1199}, {0, 0, 1200}, // both ends of the interval
                {100, 5_000, 1_299}, {100, 5_000, 1_300}, {100, 5_000, 5_000}, {5_000, 100, 1_299}, // either villager
                {5_000, 5_000, 4_999}, // the clock went back
                {Long.MAX_VALUE - 10, Long.MAX_VALUE - 10, Long.MAX_VALUE}, // the end of the interval overflows
                {Long.MIN_VALUE, Long.MIN_VALUE, Long.MIN_VALUE + 5}
        };
        onWorker(() -> new CrowdPhase().run(cut, 0, cut.length, SCOPE, firstBody(() -> {
            for (long[] times : cases) {
                source.fabrolia$setLastGossipTime(times[0]);
                partner.fabrolia$setLastGossipTime(times[1]);
                boolean returned = true;
                try {
                    source.gossip(null, partner, times[2]);
                } catch (NullPointerException sharing) {
                    returned = false; // These villagers have no gossip container to share from.
                }
                boolean expected = returned;
                moveTo(partner, 2);
                CrowdPhase.runTradeTick(source, partner, times[2], () -> {
                    assertEquals(expected, !CrowdPhase.inExclusive(), java.util.Arrays.toString(times));
                    assertEquals(expected, CrowdPhase.gossipReturnsEarly(source, partner, times[2]));
                });
            }
        }), EXECUTE));
    }

    @Test
    void foreignHooksKeepCloseTradesBehindAStop() throws Exception {
        var cut = villagers();
        var source = cut[0];
        var partner = cut[1];
        partner.fabrolia$setLastGossipTime(NOW);
        onWorker(() -> new CrowdPhase().run(cut, 0, cut.length, SCOPE, firstBody(() -> {
            moveTo(partner, 2);
            CrowdPhase.PairRules.observeTargets(List.of("net.minecraft.world.entity.npc.villager.Villager"),
                    "net.fabricmc.fabric.mixin.content.registry.VillagerMixin");
            assertTrue(CrowdPhase.tradeTickIsOrdered(source, partner, NOW), "Fabric's pickup hook is not in this path");
            CrowdPhase.PairRules.observeTargets(List.of("net.minecraft.world.entity.npc.villager.Villager"),
                    "example.mod.mixin.VillagerMixin");
            assertFalse(CrowdPhase.tradeTickIsOrdered(source, partner, NOW));
            CrowdPhase.runTradeTick(source, partner, NOW, () -> assertTrue(CrowdPhase.inExclusive()));
            moveTo(partner, 3);
            assertTrue(CrowdPhase.tradeTickIsOrdered(source, partner, NOW), "a distant tick never reaches that hook");
        }), EXECUTE));
    }
}
