package com.axalotl.fabrolia.common.mixin.entity;

import com.axalotl.fabrolia.common.utils.RunningMarks;
import com.axalotl.fabrolia.common.utils.SmallMembershipSet;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.mojang.datafixers.util.Pair;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.behavior.Behavior;
import net.minecraft.world.entity.ai.behavior.BehaviorControl;
import net.minecraft.world.entity.ai.behavior.GateBehavior;
import net.minecraft.world.entity.ai.behavior.OneShot;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.schedule.Activity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.PrimaryLevelData;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;

/** Drives the production flattened startEachNonRunningBehavior and running list against vanilla's loop shape. */
class BrainFlatBehaviorTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void activityLeavingDuringAnEntryStillStartsThatEntrysRemainingBehaviors() throws Exception {
        BrainMixin<LivingEntity> brain = new BrainMixin<>();
        Set<Activity> active = new HashSet<>(Set.of(Activity.CORE, Activity.IDLE));
        List<String> started = new ArrayList<>();
        Recording first = new Recording("first", started, () -> active.remove(Activity.CORE));
        Recording second = new Recording("second", started, null);
        Recording later = new Recording("later", started, null);
        Recording idle = new Recording("idle", started, null);

        Map<Integer, Map<Activity, Set<BehaviorControl<? super LivingEntity>>>> byPriority = new TreeMap<>();
        byPriority.put(0, entry(Activity.CORE, first, second));
        Map<Activity, Set<BehaviorControl<? super LivingEntity>>> priorityOne = new HashMap<>();
        priorityOne.putAll(entry(Activity.CORE, later));
        priorityOne.putAll(entry(Activity.IDLE, idle));
        byPriority.put(1, priorityOne);
        set(brain, "availableBehaviorsByPriority", byPriority);
        set(brain, "activeActivities", active);

        start(brain, level());

        // Vanilla reads activeActivities once per (priority, activity) entry:
        // the CORE entry that was active when reached runs to its end, the
        // later CORE entry sees it inactive, IDLE is unaffected.
        assertEquals(List.of("first", "second", "idle"), started);
    }

    @Test
    void runningListMatchesVanillasWalkOverEveryActivityInOrder() throws Exception {
        BrainMixin<LivingEntity> brain = new BrainMixin<>();
        List<String> started = new ArrayList<>();
        Recording a = new Recording("a", started, null).status(Behavior.Status.RUNNING);
        Recording b = new Recording("b", started, null);
        Recording c = new Recording("c", started, null).status(Behavior.Status.RUNNING);
        Recording d = new Recording("d", started, null).status(Behavior.Status.RUNNING);
        Recording e = new Recording("e", started, null).status(Behavior.Status.RUNNING);

        Map<Integer, Map<Activity, Set<BehaviorControl<? super LivingEntity>>>> byPriority = new TreeMap<>();
        byPriority.put(5, entry(Activity.REST, e));
        Map<Activity, Set<BehaviorControl<? super LivingEntity>>> priorityZero = new HashMap<>();
        priorityZero.putAll(entry(Activity.CORE, a, b));
        priorityZero.putAll(entry(Activity.WORK, c));
        byPriority.put(0, priorityZero);
        byPriority.put(1, entry(Activity.IDLE, d));
        set(brain, "availableBehaviorsByPriority", byPriority);
        // Only IDLE is active: vanilla collects running behaviors of inactive activities too.
        set(brain, "activeActivities", new HashSet<>(Set.of(Activity.IDLE)));

        // Vanilla's getRunningBehaviors(): priorities ascending, the inner map's own order,
        // each set in insertion order, RUNNING only.
        List<BehaviorControl<? super LivingEntity>> vanilla = new ArrayList<>();
        for (Map<Activity, Set<BehaviorControl<? super LivingEntity>>> byActivity : byPriority.values()) {
            for (Set<BehaviorControl<? super LivingEntity>> behaviors : byActivity.values()) {
                for (BehaviorControl<? super LivingEntity> behavior : behaviors) {
                    if (behavior.getStatus() == Behavior.Status.RUNNING) vanilla.add(behavior);
                }
            }
        }

        List<BehaviorControl<? super LivingEntity>> flat = running(brain);
        assertEquals(vanilla, flat);
        assertEquals(4, flat.size());

        // The list is a snapshot: a behavior that stops while the list is walked stays in it,
        // and the next call reads the statuses again.
        c.status(Behavior.Status.STOPPED);
        assertEquals(4, flat.size());
        assertEquals(3, running(brain).size());
    }

    @Test
    void callbacksSteerTheRestOfTheWalk() throws Exception {
        BrainMixin<LivingEntity> brain = new BrainMixin<>();
        Set<Activity> active = new HashSet<>(Set.of(Activity.CORE));
        List<String> started = new ArrayList<>();
        Recording startedByFirst = new Recording("startedByFirst", started, null);
        Recording first = new Recording("first", started, () -> {
            startedByFirst.status(Behavior.Status.RUNNING);
            active.add(Activity.WORK);
        });

        Map<Integer, Map<Activity, Set<BehaviorControl<? super LivingEntity>>>> byPriority = new TreeMap<>();
        // Inactive entries of different sizes, before and between the active ones.
        byPriority.put(0, entry(Activity.REST, new Recording("rest0", started, null),
                new Recording("rest1", started, null)));
        byPriority.put(1, entry(Activity.WORK, new Recording("workBeforeActivation", started, null)));
        byPriority.put(2, entry(Activity.CORE, first, startedByFirst, new Recording("last", started, null)));
        byPriority.put(3, entry(Activity.REST, new Recording("rest2", started, null)));
        byPriority.put(4, entry(Activity.WORK, new Recording("work", started, null)));
        set(brain, "availableBehaviorsByPriority", byPriority);
        set(brain, "activeActivities", active);

        start(brain, level());

        assertEquals(List.of("first", "last", "work"), started);
    }

    @Test
    void aCallbackSwitchingActivitiesSteersTheWalkLikeAHashSet() throws Exception {
        List<String> vanilla = startWhileSwitching(new HashSet<>());
        assertEquals(List.of("toRest", "core1", "rest2", "toIdle", "core3", "idle4"), vanilla);
        assertEquals(vanilla, startWhileSwitching(new SmallMembershipSet<>()));
    }

    /** Behaviors that switch the activity mid-walk the way Brain.setActiveActivity does, and one by iterator. */
    private static List<String> startWhileSwitching(Set<Activity> active) throws Exception {
        BrainMixin<LivingEntity> brain = new BrainMixin<>();
        List<String> started = new ArrayList<>();
        switchTo(active, Activity.WORK);
        Map<Integer, Map<Activity, Set<BehaviorControl<? super LivingEntity>>>> byPriority = new TreeMap<>();
        byPriority.put(0, entry(Activity.WORK, new Recording("toRest", started, () -> switchTo(active, Activity.REST))));
        byPriority.put(1, entry(Activity.CORE, new Recording("core1", started, null)));
        byPriority.put(2, entry(Activity.REST, new Recording("rest2", started, null),
                new Recording("toIdle", started, () -> {
                    active.removeIf(activity -> activity == Activity.REST);
                    active.add(Activity.IDLE);
                })));
        byPriority.put(3, entry(Activity.CORE, new Recording("core3", started, null)));
        byPriority.put(4, entry(Activity.IDLE, new Recording("idle4", started, null)));
        byPriority.put(5, entry(Activity.REST, new Recording("rest5", started, null)));
        byPriority.put(6, entry(Activity.WORK, new Recording("work6", started, null)));
        set(brain, "availableBehaviorsByPriority", byPriority);
        set(brain, "activeActivities", active);
        start(brain, level());
        return started;
    }

    private static void switchTo(Set<Activity> active, Activity next) {
        active.clear();
        active.addAll(Set.of(Activity.CORE));
        active.add(next);
    }

    @Test
    void theNextTickFollowsTheActivitiesAndBehaviorsAsTheyAreThen() throws Exception {
        BrainMixin<LivingEntity> brain = new BrainMixin<>();
        List<String> started = new ArrayList<>();
        Set<Activity> active = new SmallMembershipSet<>();
        switchTo(active, Activity.WORK);
        Map<Integer, Map<Activity, Set<BehaviorControl<? super LivingEntity>>>> byPriority = new TreeMap<>();
        byPriority.put(0, entry(Activity.REST, new Recording("rest", started, null)));
        byPriority.put(1, entry(Activity.WORK, new Recording("work", started, null)));
        set(brain, "availableBehaviorsByPriority", byPriority);
        set(brain, "activeActivities", active);

        start(brain, level());
        switchTo(active, Activity.REST);
        start(brain, level());
        // What addActivity does to the snapshot.
        byPriority.put(2, entry(Activity.REST, new Recording("added", started, null)));
        set(brain, "fabrolia$flatBehaviors", null);
        start(brain, level());

        assertEquals(List.of("work", "rest", "rest", "added"), started);
    }

    @Test
    void aGateIsStartedOnlyWhileStopped() throws Exception {
        BrainMixin<LivingEntity> brain = new BrainMixin<>();
        List<String> started = new ArrayList<>();
        GateBehavior<LivingEntity> gate = new GateBehavior<>(Map.of(), Set.of(), GateBehavior.OrderPolicy.ORDERED,
                GateBehavior.RunningPolicy.TRY_ALL, List.of(Pair.of(new Recording("child", started, null), 1)));
        Map<Integer, Map<Activity, Set<BehaviorControl<? super LivingEntity>>>> byPriority = new TreeMap<>();
        byPriority.put(0, new HashMap<>(Map.of(Activity.CORE, ordered(gate))));
        set(brain, "availableBehaviorsByPriority", byPriority);
        set(brain, "activeActivities", new HashSet<>(Set.of(Activity.CORE)));

        start(brain, level());
        start(brain, level());

        assertEquals(List.of("child"), started);
        assertEquals(List.of(gate), running(brain));
    }

    @Test
    void reportedStartsKeepTheRunningListLikeVanillas() throws Exception {
        BrainMixin<LivingEntity> brain = new BrainMixin<>();
        Tracked early = new Tracked();
        Tracked late = new Tracked();
        Tracked inactive = new Tracked();
        early.starts = true;
        early.tryStart(null, null, 0);
        Map<Integer, Map<Activity, Set<BehaviorControl<? super LivingEntity>>>> byPriority = new TreeMap<>();
        byPriority.put(0, new HashMap<>(Map.of(Activity.CORE, ordered(early, late))));
        byPriority.put(1, new HashMap<>(Map.of(Activity.REST, ordered(inactive))));
        set(brain, "availableBehaviorsByPriority", byPriority);
        set(brain, "activeActivities", new HashSet<>(Set.of(Activity.CORE)));

        assertEquals(List.of(early), running(brain));
        late.starts = true;
        start(brain, level());
        assertEquals(List.of(early, late), running(brain));
        early.doStop(null, null, 0);
        assertEquals(List.of(late), running(brain));
        // Started again, and one of an inactive activity, both from outside the brain's walk.
        early.tryStart(null, null, 0);
        inactive.starts = true;
        inactive.tryStart(null, null, 0);
        assertEquals(List.of(early, late, inactive), running(brain));

        Tracked added = new Tracked();
        byPriority.put(-1, new HashMap<>(Map.of(Activity.CORE, ordered(added))));
        set(brain, "fabrolia$flatBehaviors", null);
        assertEquals(List.of(early, late, inactive), running(brain));
        late.doStop(null, null, 0);
        assertEquals(List.of(early, inactive), running(brain));
        added.starts = true;
        added.tryStart(null, null, 0);
        late.tryStart(null, null, 0);
        assertEquals(List.of(added, early, late, inactive), running(brain));
    }

    @Test
    void sharedInstancesAndStatusOverridesAreStillListed() throws Exception {
        BrainMixin<LivingEntity> first = new BrainMixin<>();
        BrainMixin<LivingEntity> second = new BrainMixin<>();
        Tracked shared = new Tracked();
        Overriding overriding = new Overriding();
        Map<Integer, Map<Activity, Set<BehaviorControl<? super LivingEntity>>>> twice = new TreeMap<>();
        twice.put(0, new HashMap<>(Map.of(Activity.CORE, ordered(shared, overriding))));
        twice.put(1, new HashMap<>(Map.of(Activity.CORE, ordered(shared))));
        set(first, "availableBehaviorsByPriority", twice);
        Map<Integer, Map<Activity, Set<BehaviorControl<? super LivingEntity>>>> once = new TreeMap<>();
        once.put(0, new HashMap<>(Map.of(Activity.CORE, ordered(shared))));
        set(second, "availableBehaviorsByPriority", once);

        assertEquals(List.of(), running(first));
        assertEquals(List.of(), running(second));
        shared.starts = true;
        shared.tryStart(null, null, 0);
        overriding.status = Behavior.Status.RUNNING;

        assertEquals(List.of(shared, overriding, shared), running(first));
        assertEquals(List.of(shared), running(second));
    }

    @SafeVarargs
    private static Set<BehaviorControl<? super LivingEntity>> ordered(BehaviorControl<? super LivingEntity>... behaviors) {
        return new LinkedHashSet<>(List.of(behaviors));
    }

    /** A one-shot reporting its starts the way the running mark mixin makes it. */
    private static final class Tracked extends OneShot<LivingEntity> implements RunningMarks.Source {
        private RunningMarks marks;
        private int slot;
        boolean starts;

        @Override
        public boolean fabrolia$reportTo(RunningMarks next, int nextSlot) {
            if (!next.takesOver(marks)) return false;
            marks = next;
            slot = nextSlot;
            return true;
        }

        @Override public Set<MemoryModuleType<?>> getRequiredMemories() { return Set.of(); }

        @Override
        public boolean trigger(ServerLevel level, LivingEntity body, long time) {
            if (starts && marks != null) marks.started(slot);
            return starts;
        }
    }

    /** Its status does not come from tryStart, so no report can be expected from it. */
    private static final class Overriding extends Behavior<LivingEntity> implements RunningMarks.Source {
        Behavior.Status status = Behavior.Status.STOPPED;

        Overriding() {
            super(Map.of());
        }

        @Override public Behavior.Status getStatus() { return status; }
        @Override public boolean fabrolia$reportTo(RunningMarks marks, int slot) { return true; }
    }

    @Test
    void onlyVanillasOwnFreshSetIsReplaced() throws Exception {
        Method method = BrainMixin.class.getDeclaredMethod("fabrolia$activeActivitySet", HashSet.class);
        method.setAccessible(true);
        BrainMixin<LivingEntity> brain = new BrainMixin<>();
        assertInstanceOf(SmallMembershipSet.class, method.invoke(brain, new HashSet<>()));
        // Another mod's set type or contents at this point are its behavior, not ours to drop.
        HashSet<Activity> ordered = new LinkedHashSet<>();
        assertSame(ordered, method.invoke(brain, ordered));
        HashSet<Activity> filled = new HashSet<>(Set.of(Activity.CORE));
        assertSame(filled, method.invoke(brain, filled));
    }

    @Test
    void everyKindOfBehaviorReportsItsOwnStatus() throws Exception {
        BrainMixin<LivingEntity> brain = new BrainMixin<>();
        List<String> started = new ArrayList<>();
        OneShot<LivingEntity> oneShot = new OneShot<>() {
            @Override public Set<MemoryModuleType<?>> getRequiredMemories() { return Set.of(); }

            @Override
            public boolean trigger(ServerLevel level, LivingEntity body, long time) {
                started.add("oneShot");
                return true;
            }
        };
        Behavior<LivingEntity> stopped = new RefusingBehavior("stopped", started);
        // A mod may override getStatus: Behavior's own field still says STOPPED here.
        Behavior<LivingEntity> overriding = new RefusingBehavior("overriding", started) {
            @Override public Behavior.Status getStatus() { return Behavior.Status.RUNNING; }
        };
        Recording other = new Recording("other", started, null).status(Behavior.Status.RUNNING);

        Set<BehaviorControl<? super LivingEntity>> behaviors =
                new LinkedHashSet<>(List.of(oneShot, stopped, overriding, other));
        Map<Integer, Map<Activity, Set<BehaviorControl<? super LivingEntity>>>> byPriority = new TreeMap<>();
        byPriority.put(0, new HashMap<>(Map.of(Activity.CORE, behaviors)));
        set(brain, "availableBehaviorsByPriority", byPriority);
        set(brain, "activeActivities", new HashSet<>(Set.of(Activity.CORE)));

        assertEquals(List.of(overriding, other), running(brain));
        start(brain, level());
        assertEquals(List.of("oneShot", "stopped"), started);
        assertEquals(List.of(oneShot, overriding, other), running(brain));

        // The one-shot is running now, so only the refusing behavior is tried again.
        start(brain, level());
        assertEquals(List.of("oneShot", "stopped", "stopped"), started);
    }

    @SuppressWarnings("unchecked")
    private static List<BehaviorControl<? super LivingEntity>> running(BrainMixin<LivingEntity> brain) throws Exception {
        Method method = BrainMixin.class.getDeclaredMethod("fabrolia$runningFromFlat",
                net.minecraft.world.entity.ai.Brain.class, Operation.class);
        method.setAccessible(true);
        return (List<BehaviorControl<? super LivingEntity>>) method.invoke(brain, null, null);
    }

    private static Map<Activity, Set<BehaviorControl<? super LivingEntity>>> entry(
            Activity activity, Recording... behaviors) {
        Set<BehaviorControl<? super LivingEntity>> set = new LinkedHashSet<>(List.of(behaviors));
        Map<Activity, Set<BehaviorControl<? super LivingEntity>>> map = new HashMap<>();
        map.put(activity, set);
        return map;
    }

    private static void start(BrainMixin<LivingEntity> brain, ServerLevel level) throws Exception {
        Method method = BrainMixin.class.getDeclaredMethod("fabrolia$startEachFlat",
                ServerLevel.class, LivingEntity.class, Operation.class);
        method.setAccessible(true);
        method.invoke(brain, level, null, null);
    }

    private static ServerLevel level() throws Exception {
        Field theUnsafe = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        theUnsafe.setAccessible(true);
        sun.misc.Unsafe unsafe = (sun.misc.Unsafe) theUnsafe.get(null);
        ServerLevel level = (ServerLevel) unsafe.allocateInstance(ServerLevel.class);
        Field levelData = Level.class.getDeclaredField("levelData");
        levelData.setAccessible(true);
        levelData.set(level, unsafe.allocateInstance(PrimaryLevelData.class));
        return level;
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field field = BrainMixin.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static class RefusingBehavior extends Behavior<LivingEntity> {
        private final String name;
        private final List<String> started;

        RefusingBehavior(String name, List<String> started) {
            super(Map.of());
            this.name = name;
            this.started = started;
        }

        @Override
        protected boolean checkExtraStartConditions(ServerLevel level, LivingEntity body) {
            started.add(name);
            return false;
        }
    }

    private static final class Recording implements BehaviorControl<LivingEntity> {
        private final String name;
        private final List<String> started;
        private final Runnable onStart;

        Recording(String name, List<String> started, Runnable onStart) {
            this.name = name;
            this.started = started;
            this.onStart = onStart;
        }

        private Behavior.Status status = Behavior.Status.STOPPED;

        Recording status(Behavior.Status status) {
            this.status = status;
            return this;
        }

        @Override public Behavior.Status getStatus() { return status; }
        @Override public Set<MemoryModuleType<?>> getRequiredMemories() { return Set.of(); }

        @Override
        public boolean tryStart(ServerLevel level, LivingEntity body, long time) {
            started.add(name);
            if (onStart != null) onStart.run();
            return false;
        }

        @Override public void tickOrStop(ServerLevel level, LivingEntity body, long time) { }
        @Override public void doStop(ServerLevel level, LivingEntity body, long time) { }
        @Override public String debugString() { return name; }
    }
}
