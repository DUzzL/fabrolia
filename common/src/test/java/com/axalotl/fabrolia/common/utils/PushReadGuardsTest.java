package com.axalotl.fabrolia.common.utils;

import com.axalotl.fabrolia.common.testsupport.TestAsm;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.phys.AABB;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.*;

class PushReadGuardsTest {
    @Test void aHookOnTheMissPathMustStillSeeEveryCandidate() throws IOException {
        var section = TestAsm.readClass(EntitySection.class);
        var method = section.methods.stream().filter(m -> m.name.equals("getEntities")
                && m.desc.startsWith("(Lnet/minecraft/world/phys/AABB;")).findFirst().orElseThrow();
        assertTrue(PushReadGuards.isBoxLoop(method, "iterator"));
        for (var op : method.instructions) {
            if (op instanceof MethodInsnNode call && call.name.equals("intersects")) {
                var miss = (JumpInsnNode) call.getNext();
                method.instructions.insert(miss.label, callback());
                break;
            }
        }
        assertFalse(PushReadGuards.isBoxLoop(method, "iterator"));
    }

    @Test void multipartExpansionAfterSelectionAndDirectFieldWritersMustUseTheOriginalCursor() throws IOException {
        var section = TestAsm.readClass(EntitySection.class);
        var method = section.methods.stream().filter(m -> m.name.equals("getEntities")
                && m.desc.startsWith("(Lnet/minecraft/world/phys/AABB;")).findFirst().orElseThrow();
        for (var op : method.instructions) {
            if (op instanceof MethodInsnNode call && call.name.equals("iterator")) {
                method.instructions.insert(call, new MethodInsnNode(Opcodes.INVOKESTATIC, "example/Mod", "expand",
                        "(Ljava/util/Iterator;)Ljava/util/Iterator;", false));
                break;
            }
        }
        assertFalse(PushReadGuards.isBoxLoop(method, "iterator"));
        var widened = TestAsm.readClass(Entity.class);
        widened.fields.stream().filter(f -> f.name.equals("bb")).findFirst().orElseThrow().access = Opcodes.ACC_PROTECTED;
        assertFalse(PushReadGuards.observeBounds(widened));
    }

    @Test void mutableOrModdedBoxCannotExcludeCandidates() throws IOException {
        var box = TestAsm.readClass(AABB.class);
        assertTrue(PushReadGuards.nativeIntersections(box));
        box.fields.stream().filter(f -> f.name.equals("minX")).findFirst().orElseThrow().access &= ~Opcodes.ACC_FINAL;
        assertFalse(PushReadGuards.nativeIntersections(box));
        var modified = TestAsm.readClass(AABB.class);
        var test = modified.methods.stream().filter(m -> m.name.equals("intersects") && m.desc.equals("(DDDDDD)Z"))
                .findFirst().orElseThrow();
        test.instructions.insert(callback());
        assertFalse(PushReadGuards.nativeIntersections(modified));
    }

    @Test void aGetterWithObservableEffectsCannotBePruned() throws IOException {
        var entity = TestAsm.readClass(Entity.class);
        assertTrue(PushReadGuards.observeBounds(entity));
        var modified = TestAsm.readClass(Entity.class);
        var getter = modified.methods.stream().filter(m -> m.name.equals("getBoundingBox")).findFirst().orElseThrow();
        getter.instructions.insert(callback());
        assertFalse(PushReadGuards.observeBounds(modified));
    }

    private static MethodInsnNode callback() {
        return new MethodInsnNode(Opcodes.INVOKESTATIC, "example/Mod", "onRead", "()V", false);
    }
}
