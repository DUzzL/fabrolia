package com.axalotl.fabrolia.common.compat.mobs;

import net.minecraft.server.MinecraftServer;
import net.minecraft.world.entity.Mob;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.tree.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;
import static org.objectweb.asm.Opcodes.*;

class MobLockTest {
    @Test void oneWinnerAcrossTickAndEventAndNoWaitUnderLock(@TempDir Path temp) throws Exception {
        var path = temp.resolve("claims.jar");
        var helper = temp.resolve("events.jar");
        try (var out = new JarOutputStream(Files.newOutputStream(helper))) {
            String resource = ClaimTable.class.getName().replace('.', '/') + ".class";
            out.putNextEntry(new JarEntry(resource));
            try (var input = ClaimTable.class.getResourceAsStream("/" + resource)) { input.transferTo(out); }
        }
        try (var out = new JarOutputStream(Files.newOutputStream(path))) {
            out.putNextEntry(new JarEntry("META-INF/jars/events.jar"));
            Files.copy(helper, out);
            for (var type : new Class<?>[]{ClaimMob.class, WaitingMob.class, WaitingHelperMob.class}) {
                String resource = type.getName().replace('.', '/') + ".class";
                out.putNextEntry(new JarEntry(resource));
                try (var input = type.getResourceAsStream("/" + resource)) { input.transferTo(out); }
            }
        }
        var reports = MobAnalysis.scanPack(java.util.List.of(helper, path), name -> name);
        var report = reports.get(path);
        var waiting = report.mobs().get(WaitingMob.class.getName());
        assertTrue(waiting.changes().isEmpty());
        assertTrue(waiting.findings().stream().anyMatch(f -> f.reason().contains("executeBlocking")));
        var indirect = report.mobs().get(WaitingHelperMob.class.getName());
        assertTrue(indirect.changes().isEmpty());
        assertTrue(indirect.findings().stream().anyMatch(f -> f.reason().contains("managedBlock")));
        var plan = report.mobs().get(ClaimMob.class.getName()).changes().getFirst();
        assertEquals(report.hash(), plan.hash());
        assertEquals(reports.get(helper).hash(), plan.origin());
        assertEquals(2, winners(null));
        assertEquals(1, winners(plan));
    }

    private int winners(MobAnalysis.Transform change) throws Exception {
        var node = new ClassNode();
        new ClassReader(ClaimTable.class.getName()).accept(node, ClassReader.EXPAND_FRAMES);
        if (change != null) assertTrue(MobRewrite.apply(node, change));
        // Stop just after the successful check, in both versions of the same class.
        var code = MobAnalysis.method(node, "reserve", "(ILjava/lang/Runnable;)Z").instructions;
        for (var op : code) {
            if (op instanceof MethodInsnNode call && call.name.equals("put")) {
                code.insertBefore(op, new VarInsnNode(ALOAD, 1));
                code.insertBefore(op, new MethodInsnNode(INVOKEINTERFACE, "java/lang/Runnable", "run", "()V", true));
                break;
            }
        }
        var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        node.accept(writer);
        var table = new ClassLoader(getClass().getClassLoader()) {
            Class<?> load(byte[] bytes) { return defineClass(ClaimTable.class.getName(), bytes, 0, bytes.length); }
        }.load(writer.toByteArray());
        var reserve = table.getDeclaredMethod("reserve", int.class, Runnable.class);
        var event = table.getDeclaredMethod("event", int.class);
        reserve.setAccessible(true);
        event.setAccessible(true);
        var checked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        Runnable pause = () -> {
            checked.countDown();
            try { assertTrue(release.await(5, SECONDS)); }
            catch (InterruptedException e) { throw new AssertionError(e); }
        };
        var island = new FutureTask<>(() -> (boolean) reserve.invoke(null, 3, pause));
        var main = new FutureTask<>(() -> (boolean) event.invoke(null, 3));
        Thread.ofPlatform().daemon().start(island);
        try {
            assertTrue(checked.await(5, SECONDS));
            var second = Thread.ofPlatform().daemon().start(main);
            long end = System.nanoTime() + SECONDS.toNanos(3);
            while (!main.isDone() && second.getState() != Thread.State.BLOCKED) {
                if (System.nanoTime() > end) fail("event never reached the claim");
                Thread.onSpinWait();
            }
        } finally {
            release.countDown();
        }
        return (island.get(5, SECONDS) ? 1 : 0) + (main.get(5, SECONDS) ? 1 : 0);
    }
}

final class ClaimMob extends Mob {
    ClaimMob() { super(null, null); }
    @Override public void tick() { ClaimTable.reserve(getId(), null); }
}

final class ClaimTable {
    private static final Map<Integer, Integer> claimed = new HashMap<>();
    static boolean reserve(int key, Runnable checkpoint) {
        if (claimed.containsKey(key)) return false;
        claimed.put(key, 1);
        return true;
    }
    static boolean event(int key) {
        if (claimed.containsKey(key)) return false;
        claimed.put(key, 2);
        return true;
    }
}

final class WaitingHelperMob extends Mob {
    private static final Map<Integer, Integer> claimed = new HashMap<>();
    WaitingHelperMob() { super(null, null); }
    @Override public void tick() {
        int key = getId();
        MinecraftServer server = level().getServer();
        if (claimed.containsKey(key)) return;
        waitForMain(server);
        claimed.put(key, 1);
    }
    private static void waitForMain(MinecraftServer server) { server.managedBlock(server::isStopped); }
}

final class WaitingMob extends Mob {
    private static final Map<Integer, Integer> claimed = new HashMap<>();
    WaitingMob() { super(null, null); }
    @Override public void tick() { reserve(level().getServer(), getId()); }
    static void reserve(MinecraftServer server, int key) {
        if (claimed.containsKey(key)) return;
        server.executeBlocking(() -> claimed.size());
        claimed.put(key, 1);
    }
}
