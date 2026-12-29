package com.axalotl.fabrolia.fabric.gametest;

import com.google.common.collect.ImmutableList;
import com.mojang.datafixers.util.Pair;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.ai.behavior.Behavior;
import net.minecraft.world.entity.ai.behavior.BehaviorControl;
import net.minecraft.world.entity.ai.behavior.GateBehavior;
import net.minecraft.world.entity.ai.behavior.declarative.BehaviorBuilder;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.schedule.Activity;

import java.util.List;
import java.util.Map;
import java.util.Set;

public final class BrainRunningGameTest {
    @GameTest
    public void aCallbackStartsInactiveNativeControls(GameTestHelper test) {
        var shot = BehaviorBuilder.<Villager>create(i -> i.point((world, body, time) -> true));
        var gate = new GateBehavior<Villager>(Map.of(), Set.of(), GateBehavior.OrderPolicy.ORDERED,
                GateBehavior.RunningPolicy.TRY_ALL, List.of());
        var subject = test.spawnWithNoFreeWill(EntityTypes.VILLAGER, 1, 2, 1);
        var brain = subject.getBrain();
        boolean[] armed = {false};
        var starter = BehaviorBuilder.<Villager>create(i -> i.point((world, body, time) -> {
            if (!armed[0]) return false;
            test.assertTrue(shot.tryStart(world, body, time), "the callback starts the one-shot");
            test.assertTrue(gate.tryStart(world, body, time), "the callback starts the gate");
            return true;
        }));
        brain.removeAllBehaviors();
        brain.addActivity(Activity.CORE, ImmutableList.of(Pair.of(0, starter)), Set.of(), Set.of());
        brain.addActivity(Activity.REST, ImmutableList.of(Pair.of(1, shot), Pair.of(1, gate)), Set.of(), Set.of());
        brain.setCoreActivities(Set.of(Activity.CORE));
        brain.getActiveActivities().clear();
        brain.getActiveActivities().add(Activity.CORE);

        brain.tick(test.getLevel(), subject);
        armed[0] = true;
        brain.tick(test.getLevel(), subject);
        test.assertValueEqual(shot.getStatus(), Behavior.Status.STOPPED, "one-shot must stop in the running pass");
        test.assertValueEqual(gate.getStatus(), Behavior.Status.STOPPED, "empty gate must stop in the running pass");
        test.succeed();
    }

    @GameTest
    public void aSharedGateTicksAtBothVanillaPositions(GameTestHelper test) {
        var child = new RunningChild();
        var gate = new GateBehavior<Villager>(Map.of(), Set.of(), GateBehavior.OrderPolicy.ORDERED,
                GateBehavior.RunningPolicy.TRY_ALL, List.of(Pair.of(child, 1)));
        var subject = test.spawnWithNoFreeWill(EntityTypes.VILLAGER, 1, 2, 1);
        var brain = subject.getBrain();
        boolean[] armed = {false};
        var starter = BehaviorBuilder.<Villager>create(i -> i.point((world, body, time) -> {
            if (!armed[0]) return false;
            return gate.tryStart(world, body, time);
        }));
        brain.removeAllBehaviors();
        brain.addActivity(Activity.CORE, ImmutableList.of(Pair.of(0, starter)), Set.of(), Set.of());
        brain.addActivity(Activity.REST, ImmutableList.of(Pair.of(1, gate)), Set.of(), Set.of());
        brain.addActivity(Activity.WORK, ImmutableList.of(Pair.of(1, gate)), Set.of(), Set.of());
        brain.setCoreActivities(Set.of(Activity.CORE));
        brain.getActiveActivities().clear();
        brain.getActiveActivities().add(Activity.CORE);

        brain.tick(test.getLevel(), subject);
        test.assertValueEqual(child.ticks, 0, "neither gate entry is active during warm-up");
        armed[0] = true;
        brain.tick(test.getLevel(), subject);
        test.assertValueEqual(child.ticks, 2, "a running gate in two entries ticks at both positions");
        test.succeed();
    }

    private static final class RunningChild implements BehaviorControl<Villager> {
        int ticks;

        @Override public Set<MemoryModuleType<?>> getRequiredMemories() { return Set.of(); }
        @Override public Behavior.Status getStatus() { return Behavior.Status.RUNNING; }
        @Override public boolean tryStart(ServerLevel level, Villager body, long time) { return false; }
        @Override public void tickOrStop(ServerLevel level, Villager body, long time) { ticks++; }
        @Override public void doStop(ServerLevel level, Villager body, long time) {}
        @Override public String debugString() { return "RunningChild"; }
    }
}
