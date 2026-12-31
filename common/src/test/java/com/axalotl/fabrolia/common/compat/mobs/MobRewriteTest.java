package com.axalotl.fabrolia.common.compat.mobs;

import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.Mob;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.tree.ClassNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class MobRewriteTest {
    @Test void sharedVectorMapAndCounterAreDetectedAndSurviveConcurrentTurns(@TempDir Path temp) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        String name = PlantedMob.class.getName();
        String resource = name.replace('.', '/') + ".class";
        byte[] bytes;
        try (var input = getClass().getResourceAsStream("/" + resource)) {
            bytes = input.readAllBytes();
        }
        var path = temp.resolve("unsafe.jar");
        try (var jar = new JarOutputStream(Files.newOutputStream(path))) {
            jar.putNextEntry(new JarEntry(resource));
            jar.write(bytes);
        }
        var verdict = MobAnalysis.scan(path).mobs().get(name);
        assertEquals(MobAnalysis.Kind.CHECK_THEN_ACT, verdict.kind());
        assertEquals(List.of("ids", "scratch", "turns"), verdict.changes().getFirst().fields());
        var node = new ClassNode();
        new ClassReader(bytes).accept(node, ClassReader.SKIP_DEBUG);
        assertTrue(MobRewrite.apply(node, verdict.changes().getFirst()));
        ClassWriter output = new ClassWriter(0);
        node.accept(output);
        Class<?> rewritten = new ClassLoader(getClass().getClassLoader()) {
            Class<?> define(byte[] code) { return defineClass(name, code, 0, code.length); }
        }.define(output.toByteArray());
        var turn = rewritten.getDeclaredMethod("advance", int.class, float.class);
        var count = rewritten.getDeclaredMethod("count");
        var ids = rewritten.getDeclaredField("ids");
        turn.setAccessible(true);
        count.setAccessible(true);
        ids.setAccessible(true);
        int workers = 4, iterations = 1_000;
        var start = new CyclicBarrier(workers);
        List<Future<Void>> outcomes = new ArrayList<>();
        try (var pool = Executors.newFixedThreadPool(workers)) {
            for (int thread = 0; thread < workers; thread++) {
                int base = thread * iterations;
                outcomes.add(pool.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    for (int i = base; i < base + iterations; i++) assertEquals((float) i, turn.invoke(null, i, (float) i));
                    return null;
                }));
            }
            for (var outcome : outcomes) outcome.get(10, TimeUnit.SECONDS);
        }
        int total = workers * iterations;
        assertEquals((long) total, count.invoke(null));
        Map<?, ?> stored = (Map<?, ?>) ids.get(null);
        for (int i = 0; i < total; i++) assertEquals(i, stored.get(i));
    }

    @Test void allEntrancesShareAClaimButNoLockCanReachAnExternalCall() throws Exception {
        var blocked = new ClassNode();
        new ClassReader(WaitingState.class.getName()).accept(blocked, 0);
        assertNotNull(MobStateLock.prove(blocked, List.of("turns")).refusal());

        var node = new ClassNode();
        new ClassReader(ClaimState.class.getName()).accept(node, 0);
        assertTrue(MobRewrite.apply(node, new MobAnalysis.Transform(ClaimState.class.getName(), "claims", "claims",
                MobAnalysis.Mode.LOCK, List.of("owners", "turns"))));
        var writer = new ClassWriter(0);
        node.accept(writer);
        Class<?> guarded = new ClassLoader(getClass().getClassLoader()) {
            Class<?> define(byte[] bytes) { return defineClass(ClaimState.class.getName(), bytes, 0, bytes.length); }
        }.define(writer.toByteArray());
        var claim = guarded.getDeclaredMethod("claim", int.class, int.class);
        claim.setAccessible(true);
        var failure = assertThrows(java.lang.reflect.InvocationTargetException.class, () -> claim.invoke(null, 0, 0));
        assertInstanceOf(ArithmeticException.class, failure.getCause());
        var start = new CyclicBarrier(4);
        var outcomes = new ArrayList<Future<Integer>>();
        try (var pool = Executors.newFixedThreadPool(4)) {
            for (int t = 0; t < 4; t++) {
                outcomes.add(pool.submit(() -> {
                    int won = 0;
                    start.await(5, TimeUnit.SECONDS);
                    for (int key = 0; key < 500; key++) if ((boolean) claim.invoke(null, key, 1)) won++;
                    return won;
                }));
            }
            int won = 0;
            for (var outcome : outcomes) won += outcome.get(5, TimeUnit.SECONDS);
            assertEquals(500, won);
        }
    }

    @ParameterizedTest @ValueSource(ints = {0, ClassReader.EXPAND_FRAMES})
    void aRoutedMethodCanStartWithALoop(int frames) throws Exception {
        String name = LoopingState.class.getName();
        var node = new ClassNode();
        new ClassReader(name).accept(node, frames);
        assertTrue(MobEffects.apply(node, List.of("fill(I)V")));
        var writer = new ClassWriter(0);
        node.accept(writer);
        Class<?> routed = new ClassLoader(getClass().getClassLoader()) {
            Class<?> define(byte[] bytes) { return defineClass(name, bytes, 0, bytes.length); }
        }.define(writer.toByteArray());
        var fill = routed.getDeclaredMethod("fill", int.class);
        fill.setAccessible(true);
        fill.invoke(null, 3);
        var ids = routed.getDeclaredField("ids");
        ids.setAccessible(true);
        assertEquals(List.of(3, 2, 1), ids.get(null));
    }

    @Test void anEscapingViewPreventsEvenTheOtherwiseSafeCounterRewrite() throws Exception {
        var node = new ClassNode();
        new ClassReader(EscapingState.class.getName()).accept(node, ClassReader.SKIP_DEBUG);
        assertFalse(MobRewrite.apply(node, new MobAnalysis.Transform(EscapingState.class.getName(), "escaping", "escaping",
                MobAnalysis.Mode.REWRITE, List.of("turns", "ids"))));
        assertEquals("I", node.fields.stream().filter(f -> f.name.equals("turns")).findFirst().orElseThrow().desc);
    }
}

final class PlantedMob extends Mob {
    private static final Vector3f scratch = new Vector3f();
    private static final HashMap<Integer, Integer> ids = new HashMap<>();
    private static long turns;
    PlantedMob() { super(null, null); }
    @Override public void tick() { advance(getId(), getId()); }
    static float advance(int key, float x) {
        scratch.set(x, x, x);
        float value = scratch.x;
        ids.put(key, key);
        turns++;
        return value;
    }
    static long count() { return turns; }
}

final class ClaimState {
    private static final Map<Integer, Integer> owners = new HashMap<>();
    private static int turns;
    static boolean claim(int key, int divisor) {
        if (owners.containsKey(key)) return false;
        int checked = key / divisor;
        owners.put(key, checked);
        turns++;
        return true;
    }
}

final class WaitingState {
    private static int turns;
    static int reserve() {
        Thread.yield();
        return ++turns;
    }
}

final class LoopingState {
    private static final List<Integer> ids = new ArrayList<>();
    static void fill(int left) {
        while (left > 0) ids.add(left--);
    }
}

final class EscapingState {
    private static final Map<Integer, Integer> ids = new HashMap<>();
    private static int turns;
    static void tick() { turns++; }
    static Iterable<Integer> view() { return ids.values(); }
}
