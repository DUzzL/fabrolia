package com.axalotl.fabrolia.common.mixin.world;

import com.axalotl.fabrolia.api.utils.SnapshotList;
import com.axalotl.fabrolia.common.testsupport.TestAsm;
import com.llamalad7.mixinextras.sugar.ref.LocalRef;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.EntityGetter;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;

/** A loop over the players of a level while the last one of them leaves from another island. */
class PinnedPlayersTest {

    private static final class Kept<T> implements LocalRef<T> {
        private T value;

        @Override public T get() { return value; }
        @Override public void set(T next) { value = next; }
    }

    private static List<?> ask(List<?> now, Kept<List<?>> first) throws Exception {
        Method handler = EntityGetterMixin.class.getDeclaredMethod("fabrolia$searchOneList", List.class, LocalRef.class);
        handler.setAccessible(true);
        return (List<?>) handler.invoke(new EntityGetterMixin() { }, now, first);
    }

    @Test
    void vanillasLoopStaysInOneList() throws Exception {
        SnapshotList<Object> players = new SnapshotList<>(List.of("first", "second"));
        Object last = "last";
        AtomicBoolean done = new AtomicBoolean();
        CompletableFuture<Void> otherIsland = CompletableFuture.runAsync(() -> {
            while (!done.get()) {
                players.add(last);
                players.remove(last);
            }
        });
        try {
            for (int round = 0; round < 100_000; round++) {
                Kept<List<?>> first = new Kept<>();
                for (int i = 0; i < ask(players, first).size(); i++) assertNotNull(ask(players, first).get(i));
            }
        } finally {
            done.set(true);
        }
        otherIsland.get();
        List<Object> plain = new ArrayList<>();
        assertSame(plain, ask(plain, new Kept<>()), "a level without shared players keeps its own list");
    }

    /** Vanilla reads the list at the loop's condition and in its body; the mixins must see both. */
    @Test
    void theLoopsOfVanillaReadTheListTwice() throws Exception {
        assertEquals(2, reads(EntityGetter.class, "getPlayerByUUID"));
        assertEquals(2, reads(ServerLevel.class, "sendParticles"));
    }

    private static int reads(Class<?> owner, String name) throws Exception {
        int reads = 0;
        for (MethodNode method : TestAsm.readClass(owner).methods) {
            if (!method.name.equals(name)) continue;
            for (var instruction : method.instructions) {
                if (instruction instanceof MethodInsnNode call && call.name.equals("players")) reads++;
                if (instruction instanceof FieldInsnNode field && field.name.equals("players")
                        && field.getOpcode() == Opcodes.GETFIELD) reads++;
            }
        }
        return reads;
    }
}
