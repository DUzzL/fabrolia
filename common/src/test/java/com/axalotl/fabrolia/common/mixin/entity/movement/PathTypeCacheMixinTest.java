package com.axalotl.fabrolia.common.mixin.entity.movement;

import com.axalotl.fabrolia.common.testsupport.TestAsm;
import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import it.unimi.dsi.fastutil.HashCommon;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.level.pathfinder.PathTypeCache;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PathTypeCacheMixinTest {

    private static final MethodHandle STORE = handler("fabrolia$storeTogether", void.class, PathType[].class,
            int.class, PathType.class, BlockGetter.class, BlockPos.class, int.class, long.class);
    private static final MethodHandle READ =
            handler("fabrolia$readTogether", PathType.class, PathType[].class, int.class, int.class, long.class);
    private static final MethodHandle FORGET =
            handler("fabrolia$forgetTogether", void.class, PathType[].class, int.class, PathType.class, BlockPos.class);

    private static MethodHandle handler(String name, Class<?> result, Class<?>... parameters) {
        try {
            return MethodHandles.privateLookupIn(PathTypeCacheMixin.class, MethodHandles.lookup())
                    .findVirtual(PathTypeCacheMixin.class, name, MethodType.methodType(result, parameters));
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
    }

    /** The mixin's handlers in the order in which vanilla's methods call them. */
    private static final class Probe extends PathTypeCacheMixin {
        private Probe() {
            TestUnsafe.setUnchecked(PathTypeCacheMixin.class, this, "positions", new long[4096]);
        }

        private static int slot(long position) {
            return (int) HashCommon.mix(position) & 4095;
        }

        private PathType get(BlockPos pos) throws Throwable {
            long key = pos.asLong();
            return (PathType) READ.invokeExact((PathTypeCacheMixin) this, (PathType[]) null, slot(key), slot(key), key);
        }

        private void store(BlockPos pos, PathType type) throws Throwable {
            long key = pos.asLong();
            STORE.invokeExact((PathTypeCacheMixin) this, (PathType[]) null, slot(key), type, (BlockGetter) null, pos,
                    slot(key), key);
        }

        private void invalidate(BlockPos pos) throws Throwable {
            FORGET.invokeExact((PathTypeCacheMixin) this, (PathType[]) null, slot(pos.asLong()), (PathType) null, pos);
        }
    }

    private static BlockPos sameSlot(BlockPos pos) {
        for (int x = 1; ; x++) {
            BlockPos other = pos.offset(x, 0, 0);
            if (Probe.slot(other.asLong()) == Probe.slot(pos.asLong())) return other;
        }
    }

    @Test
    void everyTypeComesBackForItsOwnPositionOnly() throws Throwable {
        Probe cache = new Probe();
        BlockPos[] places = {BlockPos.ZERO, new BlockPos(-30_000_000, -64, 29_999_999), new BlockPos(17, 320, -5)};
        for (BlockPos pos : places) {
            BlockPos other = sameSlot(pos);
            for (PathType type : PathType.values()) {
                cache.invalidate(pos);
                assertNull(cache.get(pos));
                cache.store(pos, type);
                assertEquals(type, cache.get(pos));
                assertNull(cache.get(other));
                cache.invalidate(other);
                assertEquals(type, cache.get(pos), "a change at another place of the same slot");
                cache.store(other, PathType.LAVA);
                assertNull(cache.get(pos));
                cache.invalidate(pos);
                assertEquals(PathType.LAVA, cache.get(other));
            }
        }
    }

    /** Several islands search paths at once, each around positions of its own. */
    @Test
    void aSearchNeverGetsTheTypeThatAnotherIslandFound() throws Exception {
        Probe cache = new Probe();
        PathType[] types = PathType.values();
        AtomicBoolean done = new AtomicBoolean();
        LongAdder hits = new LongAdder();
        List<CompletableFuture<Void>> islands = new ArrayList<>();
        for (int island = 0; island < 4; island++) {
            int own = island * 1000;
            islands.add(CompletableFuture.runAsync(() -> {
                SplittableRandom random = new SplittableRandom(own);
                BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
                try {
                    while (!done.get()) {
                        for (int i = 0; i < 500; i++) {
                            pos.set(own + random.nextInt(16), 64 + random.nextInt(4), random.nextInt(16));
                            PathType right = types[Math.floorMod(pos.hashCode(), types.length)];
                            PathType found = cache.get(pos);
                            if (found == null) {
                                cache.store(pos, right);
                            } else {
                                hits.increment();
                                assertEquals(right, found, () -> pos.toShortString());
                            }
                        }
                    }
                } catch (Throwable failure) {
                    throw new AssertionError(failure);
                }
            }));
        }
        Thread.sleep(400L);
        done.set(true);
        for (CompletableFuture<Void> island : islands) island.get();
        assertTrue(hits.sum() > 1000L);
    }

    /** One element can only hold both because the slot is the low end of the mixed position. */
    @Test
    void vanillaUsesTheArraysAndTheSlotAsTheMixinExpects() throws Exception {
        Method index = TestUnsafe.method(PathTypeCache.class, "index", long.class);
        SplittableRandom random = new SplittableRandom(4);
        for (int i = 0; i < 1000; i++) {
            long position = random.nextLong();
            assertEquals(Probe.slot(position), index.invoke(null, position));
        }
        assertTrue(PathType.values().length < 4095);

        List<String> uses = new ArrayList<>();
        for (MethodNode method : TestAsm.readClass(PathTypeCache.class).methods) {
            if (method.name.equals("<init>")) continue;
            String array = null;
            for (var instruction : method.instructions) {
                if (instruction instanceof FieldInsnNode field) array = field.name;
                switch (instruction.getOpcode()) {
                    case Opcodes.LALOAD, Opcodes.AALOAD -> uses.add(method.name + " reads " + array);
                    case Opcodes.LASTORE, Opcodes.AASTORE -> uses.add(method.name + " writes " + array);
                    default -> {
                    }
                }
            }
        }
        assertEquals(List.of("get reads positions", "get reads pathTypes", "compute writes positions",
                "compute writes pathTypes", "invalidate reads positions", "invalidate writes pathTypes"), uses);
    }
}
