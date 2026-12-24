package com.axalotl.fabrolia.common.utils;

import com.axalotl.fabrolia.common.testsupport.TestAsm;
import com.axalotl.fabrolia.common.testsupport.TestSources;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.behavior.Behavior;
import net.minecraft.world.entity.ai.behavior.BehaviorControl;
import net.minecraft.world.entity.ai.behavior.OneShot;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.animal.armadillo.ArmadilloAi;
import net.minecraft.world.entity.monster.warden.WardenAi;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OwnOneShotTest {

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    /** What a brain does in a tick: it starts what does not run, then it stops one-shots again. */
    @Test
    void anotherMobsTurnDoesNotHideTheOwnOne() {
        List<Long> turns = new ArrayList<>();
        OneShot<LivingEntity> shared = new OneShot<>() {
            @Override
            public boolean trigger(ServerLevel level, LivingEntity body, long timestamp) {
                return turns.add(timestamp);
            }

            @Override
            public Set<MemoryModuleType<?>> getRequiredMemories() {
                return Set.of(MemoryModuleType.DIG_COOLDOWN);
            }

            @Override
            public String debugString() {
                return "shared";
            }
        };
        BehaviorControl<LivingEntity> one = new OwnOneShot<>(shared), other = new OwnOneShot<>(shared);
        assertTrue(one.tryStart(null, null, 1L));
        assertEquals(Behavior.Status.RUNNING, one.getStatus());
        assertEquals(Behavior.Status.STOPPED, other.getStatus(), "the other mob is on its own thread at this point");
        assertTrue(other.tryStart(null, null, 2L));
        one.tickOrStop(null, null, 1L);
        assertEquals(Behavior.Status.STOPPED, one.getStatus());
        assertEquals(Behavior.Status.RUNNING, other.getStatus());
        assertEquals(List.of(1L, 2L), turns);
        assertEquals(Behavior.Status.STOPPED, shared.getStatus());
        assertEquals(shared.getRequiredMemories(), one.getRequiredMemories());
        assertEquals("shared", one.debugString());
    }

    @Test
    void aTurnThatDoesNothingDoesNotRun() {
        BehaviorControl<LivingEntity> own = new OwnOneShot<>(new OneShot<>() {
            @Override
            public boolean trigger(ServerLevel level, LivingEntity body, long timestamp) {
                return false;
            }

            @Override
            public Set<MemoryModuleType<?>> getRequiredMemories() {
                return Set.of();
            }
        });
        assertFalse(own.tryStart(null, null, 1L));
        assertEquals(Behavior.Status.STOPPED, own.getStatus());
    }

    /** These are the behaviours that vanilla keeps in static fields, and each mixin covers every use of its one. */
    @Test
    void theMixinsCoverTheSharedBehaviours() throws Exception {
        assertEquals(List.of("initFightActivity DIG_COOLDOWN_SETTER"), sharedBehaviours(WardenAi.class));
        assertEquals(List.of("initCoreActivity ARMADILLO_ROLLING_OUT"), sharedBehaviours(ArmadilloAi.class));
        for (Class<?> vanilla : List.of(WardenAi.class, ArmadilloAi.class)) {
            String[] use = sharedBehaviours(vanilla).getFirst().split(" ");
            String mixin = TestSources.fabroliaSourceOrThrow(
                    "common/mixin/entity/" + vanilla.getSimpleName() + "Mixin.java");
            assertTrue(mixin.contains("method = \"" + use[0] + "\"") && mixin.contains("\"" + use[1] + ":"), mixin);
        }
    }

    private static List<String> sharedBehaviours(Class<?> vanilla) throws Exception {
        List<String> uses = new ArrayList<>();
        for (MethodNode method : TestAsm.readClass(TestAsm.readClassBytes(vanilla)).methods) {
            for (var insn : method.instructions) {
                if (insn.getOpcode() == Opcodes.GETSTATIC && insn instanceof FieldInsnNode field
                        && field.desc.startsWith("Lnet/minecraft/world/entity/ai/behavior/")) {
                    uses.add(method.name + " " + field.name);
                }
            }
        }
        return uses;
    }
}
