package com.axalotl.fabrolia.common.mixin.entity.behavior;

import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.behavior.Behavior;
import net.minecraft.world.entity.ai.behavior.BehaviorControl;
import net.minecraft.world.entity.ai.behavior.GateBehavior;
import net.minecraft.world.entity.ai.behavior.ShufflingList;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.monster.piglin.Piglin;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * Runs each scenario on the unmixed vanilla {@link GateBehavior} and on {@link GateBehaviorMixin}
 * and requires the same status reads, calls and memory erasures in the same order. In every
 * scenario a callback changes the status of a sibling.
 */
class GateBehaviorMixinTest {
    private static final long TIME = 1234L;
    private static final Behavior.Status RUNNING = Behavior.Status.RUNNING;
    private static final Behavior.Status STOPPED = Behavior.Status.STOPPED;

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void gateStopsWhenALaterTickStopsAnEarlierBehaviorThatWasStillRunning() throws Exception {
        Outcome outcome = sameAsVanilla(scene -> {
            Scripted a = scene.add("a", RUNNING);
            Scripted b = scene.add("b", RUNNING);
            scene.add("c", STOPPED);
            b.onTick = () -> {
                a.status = STOPPED;
                b.status = STOPPED;
            };
        }, Gate::tick);

        assertEquals(List.of("a.tick", "b.tick", erased(MemoryModuleType.WALK_TARGET),
                erased(MemoryModuleType.LOOK_TARGET)), outcome.calls());
        assertEquals(STOPPED, outcome.gate());
    }

    @Test
    void behaviorsStartedDuringTheTickKeepTheGateRunningAndOnlyLaterOnesTick() throws Exception {
        Outcome outcome = sameAsVanilla(scene -> {
            Scripted a = scene.add("a", STOPPED);
            Scripted b = scene.add("b", RUNNING);
            Scripted c = scene.add("c", STOPPED);
            b.onTick = () -> {
                a.status = RUNNING;
                b.status = STOPPED;
                c.status = RUNNING;
            };
            c.onTick = () -> c.status = STOPPED;
        }, Gate::tick);

        assertEquals(List.of("b.tick", "c.tick"), outcome.calls());
        assertEquals(RUNNING, outcome.gate());
    }

    @Test
    void stopSkipsASiblingStoppedByACallbackAndErasesMemoriesLast() throws Exception {
        Outcome outcome = sameAsVanilla(scene -> {
            Scripted a = scene.add("a", RUNNING);
            Scripted b = scene.add("b", RUNNING);
            scene.add("c", RUNNING);
            a.onStop = () -> {
                scene.trace.add("gate " + scene.gate.status());
                b.status = STOPPED;
            };
        }, Gate::stop);

        assertEquals(List.of("a.stop", "gate " + STOPPED, "c.stop", erased(MemoryModuleType.WALK_TARGET),
                erased(MemoryModuleType.LOOK_TARGET)), outcome.calls());
        assertEquals(STOPPED, outcome.gate());
    }

    @Test
    void theNextTickFollowsAReorderedList() throws Exception {
        Outcome outcome = sameAsVanilla(scene -> {
            scene.add("a", RUNNING);
            scene.add("b", RUNNING);
            scene.add("c", RUNNING);
        }, (gate, scene) -> {
            gate.tick(scene);
            Collections.reverse(scene.list.fabrolia$entries());
            gate.tick(scene);
        });

        assertEquals(List.of("a.tick", "b.tick", "c.tick", "c.tick", "b.tick", "a.tick"), outcome.calls());
    }

    @Test
    void runOneTriesStoppedBehaviorsUntilTheFirstSuccess() throws Exception {
        Outcome outcome = sameAsVanilla(GateBehaviorMixinTest::startScene,
                (gate, scene) -> gate.start(GateBehavior.RunningPolicy.RUN_ONE, scene));

        assertEquals(List.of("b.start", "d.start"), outcome.calls());
    }

    @Test
    void tryAllContinuesAfterASuccess() throws Exception {
        Outcome outcome = sameAsVanilla(GateBehaviorMixinTest::startScene,
                (gate, scene) -> gate.start(GateBehavior.RunningPolicy.TRY_ALL, scene));

        assertEquals(List.of("b.start", "d.start", "e.start"), outcome.calls());
    }

    /** a already runs, b fails but sets c running, d succeeds, e must be reached by TRY_ALL only. */
    private static void startScene(Scene scene) {
        scene.add("a", RUNNING);
        Scripted b = scene.add("b", STOPPED);
        Scripted c = scene.add("c", STOPPED);
        b.onStart = () -> c.status = RUNNING;
        scene.add("d", STOPPED).starts = true;
        scene.add("e", STOPPED).starts = true;
    }

    private static Outcome sameAsVanilla(Consumer<Scene> script, Action action) throws Exception {
        Outcome vanilla = run(new VanillaGate(), script, action);
        Outcome flat = run(new MixinGate(), script, action);
        assertEquals(vanilla, flat);
        return flat;
    }

    private static Outcome run(Gate gate, Consumer<Scene> script, Action action) throws Exception {
        Scene scene = new Scene(gate);
        script.accept(scene);
        gate.bind(scene);
        action.run(gate, scene);
        return new Outcome(List.copyOf(scene.trace), gate.status(),
                scene.behaviors.stream().map(behavior -> behavior.status).toList());
    }

    private static String erased(MemoryModuleType<?> type) {
        return "erase " + type;
    }

    private record Outcome(List<String> trace, Behavior.Status gate, List<Behavior.Status> behaviors) {
        /** The trace without the status reads. */
        List<String> calls() {
            return trace.stream().filter(event -> !event.endsWith("?")).toList();
        }
    }

    @FunctionalInterface
    private interface Action {
        void run(Gate gate, Scene scene) throws Exception;
    }

    private interface Gate {
        void bind(Scene scene) throws Exception;

        void tick(Scene scene);

        void stop(Scene scene);

        void start(GateBehavior.RunningPolicy policy, Scene scene) throws Exception;

        Behavior.Status status();
    }

    private static final class VanillaGate implements Gate {
        private GateBehavior<LivingEntity> gate;

        @Override
        public void bind(Scene scene) throws Exception {
            gate = new GateBehavior<>(Map.of(), scene.exitErased, GateBehavior.OrderPolicy.ORDERED,
                    GateBehavior.RunningPolicy.RUN_ONE, List.of());
            TestUnsafe.set(GateBehavior.class, gate, "behaviors", scene.list);
            TestUnsafe.set(GateBehavior.class, gate, "status", RUNNING);
        }

        @Override public void tick(Scene scene) { gate.tickOrStop(null, scene.body, TIME); }
        @Override public void stop(Scene scene) { gate.doStop(null, scene.body, TIME); }

        @Override
        public void start(GateBehavior.RunningPolicy policy, Scene scene) {
            policy.apply(scene.list.stream(), null, scene.body, TIME);
        }

        @Override public Behavior.Status status() { return gate.getStatus(); }
    }

    private static final class MixinGate implements Gate {
        private final GateBehaviorMixin<LivingEntity> gate = new GateBehaviorMixin<>();

        @Override
        public void bind(Scene scene) throws Exception {
            TestUnsafe.set(GateBehaviorMixin.class, gate, "behaviors", scene.list);
            TestUnsafe.set(GateBehaviorMixin.class, gate, "exitErasedMemories", scene.exitErased);
            TestUnsafe.set(GateBehaviorMixin.class, gate, "status", RUNNING);
        }

        private static final Operation<Void> UNEXPECTED_FALLBACK = args -> {
            throw new AssertionError("vanilla policies must not fall back to the stream");
        };

        @Override public void tick(Scene scene) { gate.fabrolia$tickGate(null, scene.body, TIME, UNEXPECTED_FALLBACK); }
        @Override public void stop(Scene scene) { gate.fabrolia$stopGate(null, scene.body, TIME, UNEXPECTED_FALLBACK); }

        @Override
        public void start(GateBehavior.RunningPolicy policy, Scene scene) throws Exception {
            TestUnsafe.invoke(TestUnsafe.method(GateBehaviorMixin.class, "fabrolia$startWithoutStream",
                    GateBehavior.RunningPolicy.class, Stream.class, ServerLevel.class, LivingEntity.class,
                    long.class, Operation.class),
                    gate, policy, scene.list.stream(), null, scene.body, TIME, UNEXPECTED_FALLBACK);
        }

        @Override
        public Behavior.Status status() {
            return (Behavior.Status) TestUnsafe.getUnchecked(GateBehaviorMixin.class, gate, "status");
        }
    }

    private static final class Scene {
        final List<String> trace = new ArrayList<>();
        final List<Scripted> behaviors = new ArrayList<>();
        final OpenShufflingList<BehaviorControl<? super LivingEntity>> list = new OpenShufflingList<>();
        final Set<MemoryModuleType<?>> exitErased = new LinkedHashSet<>();
        final Gate gate;
        final LivingEntity body;

        Scene(Gate gate) throws Exception {
            this.gate = gate;
            exitErased.add(MemoryModuleType.WALK_TARGET);
            exitErased.add(MemoryModuleType.LOOK_TARGET);
            body = TestUnsafe.allocate(Piglin.class);
            TestUnsafe.set(LivingEntity.class, body, "brain", new ErasureBrain(trace));
        }

        Scripted add(String name, Behavior.Status status) {
            Scripted behavior = new Scripted(this, name, status);
            behaviors.add(behavior);
            list.add(behavior, 1);
            return behavior;
        }
    }

    /** Stands in for {@link ShufflingListEntriesAccessor}, which is not applied in unit tests. */
    private static final class OpenShufflingList<U> extends ShufflingList<U>
            implements ShufflingListEntriesAccessor<U> {
        @Override public List<WeightedEntry<U>> fabrolia$entries() { return entries; }
    }

    private static final class ErasureBrain extends Brain<LivingEntity> {
        private final List<String> trace;

        ErasureBrain(List<String> trace) {
            this.trace = trace;
        }

        @Override
        public <U> void eraseMemory(MemoryModuleType<U> type) {
            trace.add(erased(type));
        }
    }

    private static final class Scripted implements BehaviorControl<LivingEntity> {
        private final Scene scene;
        private final String name;
        private Behavior.Status status;
        private boolean starts;
        private Runnable onStart = () -> { };
        private Runnable onTick = () -> { };
        private Runnable onStop = () -> { };

        Scripted(Scene scene, String name, Behavior.Status status) {
            this.scene = scene;
            this.name = name;
            this.status = status;
        }

        @Override
        public Behavior.Status getStatus() {
            scene.trace.add(name + "?");
            return status;
        }

        @Override public Set<MemoryModuleType<?>> getRequiredMemories() { return Set.of(); }

        @Override
        public boolean tryStart(ServerLevel level, LivingEntity body, long time) {
            called("start", body, time);
            if (starts) status = RUNNING;
            onStart.run();
            return starts;
        }

        @Override
        public void tickOrStop(ServerLevel level, LivingEntity body, long time) {
            called("tick", body, time);
            onTick.run();
        }

        @Override
        public void doStop(ServerLevel level, LivingEntity body, long time) {
            called("stop", body, time);
            status = STOPPED;
            onStop.run();
        }

        @Override public String debugString() { return name; }

        private void called(String call, LivingEntity body, long time) {
            assertSame(scene.body, body);
            assertEquals(TIME, time);
            scene.trace.add(name + "." + call);
        }
    }
}
