package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.mixin.utils.SynchronisePlugin;
import com.axalotl.fabrolia.common.regions.TickDomainsProductionPathTest.TestLevel;
import com.axalotl.fabrolia.common.utils.RandomTickSequence;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.util.ArrayList;
import java.util.List;

import static com.axalotl.fabrolia.common.testsupport.TestAsm.readClass;
import static org.junit.jupiter.api.Assertions.assertEquals;

class RandomTickSequenceTest {

    @Test
    void aWorkerHasItsOwnSequence() throws Exception {
        TickDomainsProductionPathTest.bootstrapMinecraft();
        TestLevel level = TestLevel.alloc();
        level.randValue = 5;
        int[] seen = new int[2];
        RegionWorkerThread worker = new RegionWorkerThread(() -> {
            RandomTickSequence.advance(level, 7);
            seen[0] = RandomTickSequence.last(level);
            seen[1] = level.randValue;
        }, "random-tick-sequence");
        worker.start();
        worker.join();
        assertEquals(7, seen[0]);
        assertEquals(5, seen[1], "the sequence of the level is Main's");

        assertEquals(5, RandomTickSequence.last(level));
        RandomTickSequence.advance(level, 9);
        assertEquals(9, level.randValue);
        assertEquals(7, worker.randomTickValue);
    }

    @Test
    void theFinishedLevelDrawsFromTheSequenceOfItsThread() throws Exception {
        ClassNode level = readClass(Level.class);
        new SynchronisePlugin().postApply("net.minecraft.world.level.Level", level,
                "com.axalotl.fabrolia.common.mixin.world.LevelMixin", null);
        // randValue = randValue * 3 + 1013904223; int val = randValue >> 2;
        assertEquals(List.of("getBlockRandomPos last", "getBlockRandomPos advance", "getBlockRandomPos last"),
                draws(level));
        assertEquals(List.of("<init>"), fieldUses(level), "a level starts with a value of its own");
    }

    @Test
    void lithiumsOwnDrawsAreCoveredToo() throws Exception {
        ClassNode position = readClass("net/caffeinemc/mods/lithium/mixin/alloc/chunk_random/LevelMixin");
        assertEquals(3, RandomTickSequence.Transform.apply(position));
        assertEquals(List.of(), fieldUses(position));

        ClassNode index = readClass(
                "net/caffeinemc/mods/lithium/mixin/world/chunk_ticking/random_block_ticking/ServerLevelMixin");
        new SynchronisePlugin().postApply("net.minecraft.server.level.ServerLevel", index,
                "com.axalotl.fabrolia.common.mixin.world.ServerLevelMixin", null);
        assertEquals(3, draws(index).size());
        assertEquals(List.of(), fieldUses(index));
    }

    private static List<String> draws(ClassNode owner) {
        List<String> draws = new ArrayList<>();
        for (MethodNode method : owner.methods) {
            method.instructions.forEach(node -> {
                if (node instanceof MethodInsnNode call
                        && call.owner.equals(RandomTickSequence.class.getName().replace('.', '/'))) {
                    draws.add(method.name + " " + call.name);
                }
            });
        }
        return draws;
    }

    private static List<String> fieldUses(ClassNode owner) {
        List<String> uses = new ArrayList<>();
        for (MethodNode method : owner.methods) {
            method.instructions.forEach(node -> {
                if (node instanceof FieldInsnNode use && use.name.equals("randValue")) uses.add(method.name);
            });
        }
        return uses;
    }
}
