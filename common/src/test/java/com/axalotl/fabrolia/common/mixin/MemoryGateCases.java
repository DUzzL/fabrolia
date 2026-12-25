package com.axalotl.fabrolia.common.mixin;

import com.axalotl.fabrolia.common.utils.FlatBehaviors;
import com.axalotl.fabrolia.common.utils.MemoryGate;
import com.google.common.collect.ImmutableMap;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.GlobalPos;
import net.minecraft.nbt.NbtOps;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.behavior.Behavior;
import net.minecraft.world.entity.ai.behavior.OneShot;
import net.minecraft.world.entity.ai.behavior.declarative.BehaviorBuilder;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.MemorySlot;
import net.minecraft.world.entity.ai.memory.MemoryStatus;
import net.minecraft.world.entity.monster.piglin.Piglin;
import net.minecraft.world.level.Level;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.allocate;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Loaded by {@link MemoryGateMixinsTest}'s transforming loader. */
final class MemoryGateCases {
    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static final MemoryModuleType<?> A = MemoryModuleType.HOME;
    private static final MemoryModuleType<?> B = MemoryModuleType.JOB_SITE;
    private static final MemoryModuleType<?> C = MemoryModuleType.WALK_TARGET;
    private static final MemoryModuleType<?> D = MemoryModuleType.LOOK_TARGET;
    private static final MemoryModuleType<?> E = MemoryModuleType.ATTACK_TARGET;
    private static final MemoryModuleType<?> F = MemoryModuleType.INTERACTION_TARGET;
    private static final List<String> TRACE = new ArrayList<>();

    private record Case(OneShot<LivingEntity> oneShot, List<MemoryModuleType<?>> memories, Object... gate) {}

    static void declarative() throws Exception {
        OneShot<LivingEntity> one = BehaviorBuilder.create(i -> i.group(i.present(MemoryModuleType.HOME))
                .apply(i, a -> (level, body, time) -> ran()));
        OneShot<LivingEntity> two = BehaviorBuilder.create(i -> i.group(
                i.present(MemoryModuleType.HOME), i.absent(MemoryModuleType.JOB_SITE))
                .apply(i, (a, b) -> (level, body, time) -> ran()));
        OneShot<LivingEntity> three = BehaviorBuilder.create(i -> i.group(
                i.absent(MemoryModuleType.HOME), i.registered(MemoryModuleType.JOB_SITE),
                i.present(MemoryModuleType.WALK_TARGET))
                .apply(i, (a, b, c) -> (level, body, time) -> ran()));
        OneShot<LivingEntity> four = BehaviorBuilder.create(i -> i.group(
                i.registered(MemoryModuleType.HOME), i.present(MemoryModuleType.JOB_SITE),
                i.absent(MemoryModuleType.WALK_TARGET), i.present(MemoryModuleType.LOOK_TARGET))
                .apply(i, (a, b, c, d) -> (level, body, time) -> ran()));
        // ap5 and ap6 are Applicative defaults: they evaluate the later arguments first.
        OneShot<LivingEntity> five = BehaviorBuilder.create(i -> i.group(
                i.present(MemoryModuleType.HOME), i.present(MemoryModuleType.JOB_SITE),
                i.absent(MemoryModuleType.WALK_TARGET), i.registered(MemoryModuleType.LOOK_TARGET),
                i.present(MemoryModuleType.ATTACK_TARGET))
                .apply(i, (a, b, c, d, e) -> (level, body, time) -> ran()));
        OneShot<LivingEntity> six = BehaviorBuilder.create(i -> i.group(
                i.present(MemoryModuleType.HOME), i.present(MemoryModuleType.JOB_SITE),
                i.absent(MemoryModuleType.WALK_TARGET), i.registered(MemoryModuleType.LOOK_TARGET),
                i.present(MemoryModuleType.ATTACK_TARGET), i.absent(MemoryModuleType.INTERACTION_TARGET))
                .apply(i, (a, b, c, d, e, f) -> (level, body, time) -> ran()));
        // Nothing after a behavior's own code may reject: it has to run first.
        OneShot<LivingEntity> triggered = BehaviorBuilder.create(i -> i.group(
                i.present(MemoryModuleType.HOME),
                i.ifTriggered((level, body, time) -> TRACE.add("side effect")),
                i.present(MemoryModuleType.JOB_SITE))
                .apply(i, (a, side, b) -> (level, body, time) -> ran()));
        OneShot<LivingEntity> mapped = BehaviorBuilder.create(i -> i.group(
                i.map(value -> {
                    TRACE.add("map");
                    return value;
                }, i.present(MemoryModuleType.HOME)),
                i.present(MemoryModuleType.JOB_SITE))
                .apply(i, (a, b) -> (level, body, time) -> ran()));
        OneShot<LivingEntity> sequence = BehaviorBuilder.sequence(
                (level, body, time) -> TRACE.add("first"), one);

        check(new Case(one, List.of(A), A, MemoryStatus.VALUE_PRESENT));
        check(new Case(two, List.of(A, B), A, MemoryStatus.VALUE_PRESENT, B, MemoryStatus.VALUE_ABSENT));
        check(new Case(three, List.of(A, B, C), A, MemoryStatus.VALUE_ABSENT, B, MemoryStatus.REGISTERED,
                C, MemoryStatus.VALUE_PRESENT));
        check(new Case(four, List.of(A, B, C, D), A, MemoryStatus.REGISTERED, B, MemoryStatus.VALUE_PRESENT,
                C, MemoryStatus.VALUE_ABSENT, D, MemoryStatus.VALUE_PRESENT));
        check(new Case(five, List.of(A, B, C, D, E), C, MemoryStatus.VALUE_ABSENT, D, MemoryStatus.REGISTERED,
                E, MemoryStatus.VALUE_PRESENT, A, MemoryStatus.VALUE_PRESENT, B, MemoryStatus.VALUE_PRESENT));
        check(new Case(six, List.of(A, B, C, D, E, F), D, MemoryStatus.REGISTERED, E, MemoryStatus.VALUE_PRESENT,
                F, MemoryStatus.VALUE_ABSENT, A, MemoryStatus.VALUE_PRESENT, B, MemoryStatus.VALUE_PRESENT,
                C, MemoryStatus.VALUE_ABSENT));
        check(new Case(triggered, List.of(A, B), A, MemoryStatus.VALUE_PRESENT));
        check(new Case(mapped, List.of(A, B), A, MemoryStatus.VALUE_PRESENT));
        check(new Case(sequence, List.of(A)));
    }

    /**
     * Each memory is unregistered, empty or set. {@code trigger} is the ungated original; the
     * brains are mixed, so the gate reads their slot arrays.
     */
    private static void check(Case test) throws Exception {
        MemoryGate gate = gate(test.oneShot);
        if (test.gate.length == 0) {
            assertNull(gate);
        } else {
            assertNotNull(gate);
            List<Object> recorded = new ArrayList<>();
            for (int i = 0; i < gate.types().length; i++) {
                recorded.add(gate.types()[i]);
                recorded.add(gate.statuses()[i]);
            }
            assertArrayEquals(test.gate, recorded.toArray());
        }
        int states = (int) Math.pow(3, test.memories.size());
        for (int state = 0; state < states; state++) {
            Body body = body();
            for (int i = 0, rest = state; i < test.memories.size(); i++, rest /= 3) {
                if (rest % 3 != 0) register(body.brain, test.memories.get(i));
                if (rest % 3 == 2) set(body.brain, test.memories.get(i), "value");
            }
            TRACE.clear();
            boolean original = test.oneShot.trigger(null, body, 1);
            List<String> originalTrace = List.copyOf(TRACE);
            TRACE.clear();
            body.brainReads = 0;
            boolean gated = FlatBehaviors.tryStart(test.oneShot, null, body, 1);
            assertEquals(original, gated, "state " + state);
            assertEquals(originalTrace, TRACE, "state " + state);
            if (gate != null && !gate.holds(body.brain)) {
                assertEquals(1, body.brainReads, "a rejected trigger is not walked, state " + state);
            }
        }
    }

    static void lifecycle() throws Exception {
        OneShot<LivingEntity> oneShot = BehaviorBuilder.create(i -> i.group(
                i.present(MemoryModuleType.HOME), i.absent(MemoryModuleType.JOB_SITE))
                .apply(i, (a, b) -> (level, body, time) -> ran()));
        Body body = body();
        register(body.brain, A);
        register(body.brain, B);
        assertNotNull(((MemoryGate.Slots) (Object) body.brain).fabrolia$memorySlots(), "the gate reads slots");
        GlobalPos site = GlobalPos.of(Level.OVERWORLD, BlockPos.ZERO);
        assertFalse(starts(oneShot, body));

        set(body.brain, A, site);
        assertTrue(starts(oneShot, body));

        body.brain.setMemoryWithExpiry(MemoryModuleType.JOB_SITE, site, 1);
        assertFalse(starts(oneShot, body));
        // A run-out timer erases at the next forget pass, not at a read.
        forget(body.brain);
        assertFalse(starts(oneShot, body));
        forget(body.brain);
        assertTrue(starts(oneShot, body));

        body.brain.eraseMemory(MemoryModuleType.HOME);
        assertFalse(starts(oneShot, body));
        set(body.brain, A, site);
        body.brain.clearMemories();
        assertFalse(starts(oneShot, body));

        set(body.brain, A, site);
        var encoded = Brain.Packed.CODEC.encodeStart(NbtOps.INSTANCE, body.brain.pack()).getOrThrow();
        Brain.Packed packed = Brain.Packed.CODEC.parse(NbtOps.INSTANCE, encoded).getOrThrow();
        List<MemoryModuleType<?>> types = List.of(A, B);
        body.brain = Brain.<Piglin>provider(types, List.of(), ignored -> List.of()).makeBrain(body, packed);
        assertTrue(starts(oneShot, body));
        set(body.brain, B, site);
        assertFalse(starts(oneShot, body));
    }

    static void behaviorEntry() throws Exception {
        Map<MemoryModuleType<?>, MemoryStatus> condition = ImmutableMap.of(
                A, MemoryStatus.VALUE_PRESENT, B, MemoryStatus.VALUE_ABSENT, C, MemoryStatus.REGISTERED);
        Probe fixed = new Probe(condition);
        List<MemoryModuleType<?>> memories = List.of(A, B, C);
        for (int state = 0; state < 27; state++) {
            Body body = body();
            for (int i = 0, rest = state; i < 3; i++, rest /= 3) {
                if (rest % 3 != 0) register(body.brain, memories.get(i));
                if (rest % 3 == 2) set(body.brain, memories.get(i), "value");
            }
            boolean expected = body.brain.checkMemory(A, MemoryStatus.VALUE_PRESENT)
                    && body.brain.checkMemory(B, MemoryStatus.VALUE_ABSENT)
                    && body.brain.checkMemory(C, MemoryStatus.REGISTERED);
            assertEquals(expected, fixed.required(body), "state " + state);
        }
        var field = Behavior.class.getDeclaredField("fabrolia$entryGate");
        field.setAccessible(true);
        assertNotNull(field.get(fixed), "the gate mixin applied");

        // A map that can still change is asked every time.
        Map<MemoryModuleType<?>, MemoryStatus> live = new HashMap<>();
        Probe changing = new Probe(live);
        Body body = body();
        assertTrue(changing.required(body));
        live.put(A, MemoryStatus.VALUE_PRESENT);
        assertFalse(changing.required(body));
    }

    private static final class Probe extends Behavior<LivingEntity> {
        Probe(Map<MemoryModuleType<?>, MemoryStatus> condition) {
            super(condition);
        }

        boolean required(LivingEntity body) {
            return hasRequiredMemories(body);
        }
    }

    private static final class Body extends Piglin {
        Brain<Piglin> brain;
        int brainReads;

        private Body() {
            super(null, null);
        }

        @Override
        public Brain<Piglin> getBrain() {
            brainReads++;
            return brain;
        }
    }

    private static boolean ran() {
        TRACE.add("run");
        return true;
    }

    private static Body body() throws Exception {
        Body body = allocate(Body.class);
        // Made like a mob's: the empty brain of other entities has no slot array.
        body.brain = Brain.<Piglin>provider(List.of(), List.of(), ignored -> List.of()).makeBrain(body, Brain.Packed.EMPTY);
        return body;
    }

    @SuppressWarnings("unchecked")
    private static void register(Brain<?> brain, MemoryModuleType<?> type) throws Exception {
        var field = Brain.class.getDeclaredField("memories");
        field.setAccessible(true);
        ((Map<MemoryModuleType<?>, MemorySlot<?>>) field.get(brain)).putIfAbsent(type, MemorySlot.create());
    }

    @SuppressWarnings("unchecked")
    private static <T> void set(Brain<?> brain, MemoryModuleType<?> type, T value) {
        brain.setMemory((MemoryModuleType<T>) type, value);
    }

    private static boolean starts(OneShot<LivingEntity> oneShot, Body body) {
        TRACE.clear();
        boolean started = FlatBehaviors.tryStart(oneShot, null, body, 1);
        assertEquals(started, !TRACE.isEmpty());
        return started;
    }

    private static void forget(Brain<?> brain) throws Exception {
        var method = Brain.class.getDeclaredMethod("forgetOutdatedMemories");
        method.setAccessible(true);
        method.invoke(brain);
    }

    private static MemoryGate gate(OneShot<?> oneShot) throws Exception {
        var field = OneShot.class.getDeclaredField("fabrolia$memoryGate");
        field.setAccessible(true);
        return (MemoryGate) field.get(oneShot);
    }
}
