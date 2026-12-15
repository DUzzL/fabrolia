package com.axalotl.fabrolia.common.mixin.utils;

import it.unimi.dsi.fastutil.objects.ReferenceLinkedOpenHashSet;
import it.unimi.dsi.fastutil.objects.ReferenceSets;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;

import java.io.IOException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static com.axalotl.fabrolia.common.testsupport.TestAsm.annotation;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.annotationValue;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.readClass;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The holder tag set must live in classes the blanket synchronization leaves alone. */
class HolderReferenceTagsMixinTest {
    private static final String PACKAGE = "com/axalotl/fabrolia/common/mixin/utils/";

    @Test
    void tagSetClassesStayOutsideTheBlanketSync() throws IOException {
        Set<String> blanket = new HashSet<>();
        for (String mixin : List.of("FastUtilSynchronizeMixin", "SyncAllMixin")) {
            for (Object target : (List<?>) annotationValue(annotation(readClass(PACKAGE + mixin),
                    "Lorg/spongepowered/asm/mixin/Mixin;"), "value")) {
                blanket.add(((Type) target).getInternalName());
            }
        }
        assertTrue(blanket.contains("it/unimi/dsi/fastutil/objects/ReferenceOpenHashSet"),
                "vanilla's tag set class is no longer synchronized; HolderReferenceTagsMixin can go");

        Set<String> created = new HashSet<>();
        for (MethodNode method : readClass(PACKAGE + "HolderReferenceTagsMixin").methods) {
            for (AbstractInsnNode insn : method.instructions) {
                if (insn.getOpcode() == Opcodes.NEW) created.add(((TypeInsnNode) insn).desc);
            }
        }
        assertEquals(Set.of(Type.getInternalName(ReferenceLinkedOpenHashSet.class)), created);

        Class<?> wrapper = ReferenceSets.unmodifiable(new ReferenceLinkedOpenHashSet<>()).getClass();
        for (Class<?> start : List.of(ReferenceLinkedOpenHashSet.class, wrapper)) {
            for (Class<?> type = start; type != null; type = type.getSuperclass()) {
                assertFalse(blanket.contains(Type.getInternalName(type)), type.getName());
            }
        }
    }
}
