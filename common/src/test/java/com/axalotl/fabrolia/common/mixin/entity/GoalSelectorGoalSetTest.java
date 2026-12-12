package com.axalotl.fabrolia.common.mixin.entity;

import com.axalotl.fabrolia.common.config.FabroliaConfig;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.entity.ai.goal.GoalSelector;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Isolated
class GoalSelectorGoalSetTest {
    private boolean disabled;
    private boolean regions;

    @BeforeEach
    void remember() {
        disabled = FabroliaConfig.disabled;
        regions = FabroliaConfig.enableRegionThreading;
    }

    @AfterEach
    void restore() {
        FabroliaConfig.disabled = disabled;
        FabroliaConfig.enableRegionThreading = regions;
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void flatModeKeepsGoalOrderAndPeerTraversalSafe(boolean startsDisabled) throws Exception {
        FabroliaConfig.disabled = startsDisabled;
        FabroliaConfig.enableRegionThreading = true;
        GoalSelector selector = mixedSelector();
        List<Goal> started = new ArrayList<>();
        Goal first = movementGoal(started);
        Goal second = movementGoal(started);
        Goal replacement = movementGoal(started);
        selector.addGoal(1, first);
        selector.addGoal(1, second);

        FabroliaConfig.enableRegionThreading = false;
        FabroliaConfig.disabled = false;
        selector.tick();
        assertEquals(List.of(first), started, "the first equal-priority goal wins the shared flag");

        var cutReady = new CountDownLatch(1);
        var changed = new CountDownLatch(1);
        var peer = new FutureTask<>(() -> {
            var goals = selector.getAvailableGoals().iterator();
            cutReady.countDown();
            assertTrue(changed.await(3, TimeUnit.SECONDS));
            List<Goal> encountered = new ArrayList<>();
            goals.forEachRemaining(goal -> encountered.add(goal.getGoal()));
            return encountered;
        });
        Thread.ofVirtual().start(peer);
        try {
            assertTrue(cutReady.await(3, TimeUnit.SECONDS));
            selector.removeAllGoals(goal -> true);
            selector.addGoal(1, replacement);
        } finally {
            changed.countDown();
        }
        assertEquals(List.of(first, second), peer.get(3, TimeUnit.SECONDS));
        selector.tick();
        assertEquals(List.of(first, replacement), started);
    }

    private static Goal movementGoal(List<Goal> started) {
        Goal goal = new Goal() {
            @Override public boolean canUse() { return true; }
            @Override public void start() { started.add(this); }
        };
        goal.setFlags(EnumSet.of(Goal.Flag.MOVE));
        return goal;
    }

    /** Apply the constructor injection to a vanilla selector in the non-Mixin test JVM. */
    private static GoalSelector mixedSelector() throws Exception {
        var selector = new GoalSelector();
        var mixin = new GoalSelectorMixin();
        Field mixinGoals = GoalSelectorMixin.class.getDeclaredField("availableGoals");
        mixinGoals.setAccessible(true);
        mixinGoals.set(mixin, selector.getAvailableGoals());
        Method tail = GoalSelectorMixin.class.getDeclaredMethod("fabrolia$orderedConcurrentGoals", CallbackInfo.class);
        tail.setAccessible(true);
        tail.invoke(mixin, (Object) null);

        Field vanillaGoals = GoalSelector.class.getDeclaredField("availableGoals");
        vanillaGoals.setAccessible(true);
        vanillaGoals.set(selector, mixinGoals.get(mixin));
        return selector;
    }
}
