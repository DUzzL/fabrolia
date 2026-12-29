package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.animal.cow.Cow;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.Isolated;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

import static org.junit.jupiter.api.Assertions.*;

@Isolated
@Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class MobClaimsTest {
    @BeforeAll static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test void bothPickersSeeTheItemButTheFirstConsumesIt() throws Exception {
        var animals = new Actor[]{actor(), actor()};
        var drop = TestUnsafe.allocate(Drop.class);
        drop.items = new ItemStack(new Holder.Direct<>(Items.WHEAT,
                DataComponentMap.builder().set(DataComponents.MAX_STACK_SIZE, 64).build()), 3);
        List<Integer> takers = new ArrayList<>();
        pair(animals, i -> {
            assertEquals(3, drop.getItem().getCount());
            MobTurn.record(() -> MobClaims.pickup(animals[i], null, drop, () -> {
                takers.add(i);
                drop.items = ItemStack.EMPTY;
            }));
        });
        assertEquals(List.of(0), takers);
        assertTrue(drop.getItem().isEmpty());
    }

    @Test void twoParentsOfTheSamePairProduceOneChild() throws Exception {
        var parents = new Actor[]{actor(), actor()};
        List<Integer> births = new ArrayList<>();
        pair(parents, i -> {
            var first = parents[i];
            var second = parents[1 - i];
            assertTrue(first.canMate(second));
            MobTurn.record(() -> MobClaims.breed(first, second, () -> {
                births.add(i);
                first.resetLove();
                second.resetLove();
            }));
        });
        assertEquals(List.of(0), births);
        assertFalse(parents[0].isInLove());
        assertFalse(parents[1].isInLove());
    }

    @Test void anAlreadyRunningGoalMayStillReachADifferentPartner() throws Exception {
        Actor a = actor(), b = actor(), c = actor();
        var initiators = new Actor[]{a, b};
        var partners = new Actor[]{b, c};
        List<Integer> births = new ArrayList<>();
        pair(initiators, i -> {
            Actor self = initiators[i], mate = partners[i];
            assertTrue(self.canMate(mate), "both goals started before either birth");
            MobTurn.record(() -> MobClaims.breed(self, mate, () -> {
                births.add(i);
                self.resetLove();
                mate.resetLove();
            }));
        });
        assertEquals(List.of(0, 1), births);
        assertFalse(c.isInLove());
    }

    @Test void aHelperHandingTheActorToMainIsNotAParallelBody() throws Exception {
        var before = MobTurn.statistics();
        var action = new java.util.concurrent.FutureTask<Void>(() -> {
            var worker = (RegionWorkerThread) Thread.currentThread();
            worker.islandDispatchInFlight = true;
            var turn = new MobTurn();
            turn.enter(worker, null, reason -> fail(reason));
            turn.leave(worker);
            return null;
        });
        new RegionWorkerThread(action, "handoff", new RegionWorkerPool(1), 0).start();
        action.get(3, java.util.concurrent.TimeUnit.SECONDS);
        assertEquals(before, MobTurn.statistics());
    }

    @Test void ordinaryVibrationsHaveNoSourceOverride() {
        var context = new GameEvent.Context(null, null);
        assertNull(MobEvent.replay(context));
    }

    private static void pair(Actor[] actors, IntConsumer decision) {
        MobTurn[] turns = {new MobTurn(), new MobTurn()};
        var batch = new MobBatch(new MobBatch.Turns() {
            @Override public void run(int index, Consumer<String> gate) {
                RegionWorkerThread worker = (RegionWorkerThread) Thread.currentThread();
                worker.islandDispatchInFlight = true;
                turns[index].enter(worker, null, gate);
                try { decision.accept(index); }
                finally { turns[index].leave(worker); }
            }
            @Override public void apply(int index, String reason) { turns[index].apply(actors[index]); }
        }, task -> {
            var worker = new RegionWorkerThread(task, "claims");
            worker.setDaemon(true);
            worker.start();
        }, 2);
        batch.finish(null);
    }

    private static Actor actor() throws Exception {
        Actor actor = TestUnsafe.allocate(Actor.class);
        TestUnsafe.set(Entity.class, actor, "position", Vec3.ZERO);
        TestUnsafe.set(Entity.class, actor, "level", TestUnsafe.allocate(TickDomainsProductionPathTest.TestLevel.class));
        actor.setInLoveTime(600);
        return actor;
    }

    private static final class Actor extends Cow {
        private Actor() { super(null, null); }
        @Override public boolean isAlive() { return true; }
        @Override public boolean isPanicking() { return false; }
        @Override public boolean wantsToPickUp(ServerLevel level, ItemStack stack) { return true; }
    }

    private static final class Drop extends ItemEntity {
        private ItemStack items;
        private Drop() { super(null, null); }
        @Override public ItemStack getItem() { return items; }
    }
}
