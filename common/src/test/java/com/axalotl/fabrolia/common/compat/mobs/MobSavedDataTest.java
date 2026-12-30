package com.axalotl.fabrolia.common.compat.mobs;

import com.mojang.serialization.Codec;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.tree.ClassNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.FutureTask;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

class MobSavedDataTest {
    @Test void dirtyRetirementCannotDispatchAnOverriddenWait() throws Exception {
        var node = new ClassNode();
        new ClassReader(DirtyCallbackData.class.getName()).accept(node, 0);
        assertEquals("dirty callback", MobSavedData.prove(node).refusal());
    }

    @Test void encodeAndDirtyRetirementAreOneSectionWithRespectToWriters(@TempDir Path temp) throws Exception {
        Path path = temp.resolve("data.jar");
        try (var out = new JarOutputStream(Files.newOutputStream(path))) {
            for (var type : new Class<?>[]{DataMob.class, CounterData.class, ReaderMob.class}) {
                String resource = type.getName().replace('.', '/') + ".class";
                out.putNextEntry(new JarEntry(resource));
                try (var input = type.getResourceAsStream("/" + resource)) { input.transferTo(out); }
            }
        }
        var report = MobAnalysis.scan(path);
        var update = report.mobs().get(DataMob.class.getName());
        var read = report.mobs().get(ReaderMob.class.getName());
        assertEquals("write+dirty", update.data().getFirst().tick());
        assertEquals(MobAnalysis.Scope.DIMENSION, update.data().getFirst().scope());
        assertEquals("read", read.data().getFirst().tick());
        assertEquals(MobAnalysis.Scope.GLOBAL, read.data().getFirst().scope());
        var node = new ClassNode();
        new ClassReader(CounterData.class.getName()).accept(node, 0);
        var plan = update.changes().getFirst();
        assertEquals(plan, read.changes().getFirst());
        assertTrue(MobRewrite.apply(node, plan));
        var writer = new ClassWriter(0);
        node.accept(writer);
        var data = new ClassLoader(getClass().getClassLoader()) {
            Class<?> load(byte[] bytes) { return defineClass(CounterData.class.getName(), bytes, 0, bytes.length); }
        }.load(writer.toByteArray());
        var ctor = data.getDeclaredConstructor(int.class);
        var value = data.getDeclaredMethod("value");
        var add = data.getDeclaredMethod("add");
        ctor.setAccessible(true);
        value.setAccessible(true);
        add.setAccessible(true);
        var counter = (SavedData) ctor.newInstance(7);
        counter.setDirty();
        var pending = new FutureTask<>(() -> add.invoke(counter));
        var codec = data.getDeclaredField("CODEC");
        codec.setAccessible(true);
        @SuppressWarnings("unchecked")
        var type = new SavedDataType<>(Identifier.parse("test:counter"), () -> counter, (Codec<SavedData>) codec.get(null), null);
        MobStateLock.collect(type, Optional.of(counter), (key, saved) -> {
            assertTrue(saved.get().isDirty());
            var second = Thread.ofPlatform().daemon().start(pending);
            long end = System.nanoTime() + SECONDS.toNanos(3);
            while (!pending.isDone() && second.getState() != Thread.State.BLOCKED) {
                if (System.nanoTime() > end) fail("writer did not reach update");
                Thread.onSpinWait();
            }
            assertEquals(7, assertDoesNotThrow(() -> value.invoke(counter)));
            saved.get().setDirty(false);
        });
        pending.get(5, SECONDS);
        assertEquals(8, value.invoke(counter));
        assertTrue(counter.isDirty(), "a change after the snapshot must reach the next save");
    }
}

final class CounterData extends SavedData {
    static final Codec<CounterData> CODEC = Codec.INT.xmap(CounterData::new, CounterData::value);
    private int value;
    CounterData(int value) { this.value = value; }
    int value() { return value; }
    void add() { value++; setDirty(); }
}

final class DirtyCallbackData extends SavedData {
    static final Codec<DirtyCallbackData> CODEC = Codec.INT.xmap(DirtyCallbackData::new, DirtyCallbackData::value);
    static final java.util.concurrent.CompletableFuture<Void> ack = new java.util.concurrent.CompletableFuture<>();
    private int value;
    DirtyCallbackData(int value) { this.value = value; }
    int value() { return value; }
    void add() { value++; setDirty(); }
    @Override public void setDirty(boolean dirty) { ack.join(); super.setDirty(dirty); }
}

final class DataMob extends Mob {
    private final SavedDataType<CounterData> type;
    DataMob(SavedDataType<CounterData> type) { super(null, null); this.type = type; }
    @Override public void tick() { ((ServerLevel) level()).getDataStorage().computeIfAbsent(type).add(); }
}

final class ReaderMob extends Mob {
    private final SavedDataType<CounterData> type;
    ReaderMob(SavedDataType<CounterData> type) { super(null, null); this.type = type; }
    @Override public void tick() { level().getServer().getDataStorage().computeIfAbsent(type).value(); }
}
