package com.axalotl.fabrolia.common.mixin.carpet;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.annotation;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.annotationValueNonNull;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.callCount;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.firstNestedAnnotation;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.hasAnnotation;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.method;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.opcodeCount;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.readClass;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.readJarClass;

/** Exact-artifact and fail-stop wiring proof for Carpet's opaque task waits. */
class CarpetThreadValueBlockingWaitMixinTest {

    private static final String MIXIN =
            "com/axalotl/fabrolia/common/mixin/carpet/CarpetThreadValueBlockingWaitMixin";
    private static final String THREAD_VALUE = "carpet/script/value/ThreadValue";
    private static final String CARPET_VALUE = "Lcarpet/script/value/Value;";
    private static final String CALLBACK =
            "org/spongepowered/asm/mixin/injection/callback/CallbackInfoReturnable";
    private static final String GUARD =
            "com/axalotl/fabrolia/common/regions/RegionMainBlockingWaitGuard";
    private static final String GUARD_METHOD = "failIfCurrentThreadParticipates";
    private static final String GUARD_DESC = "(Ljava/lang/String;)V";

    @Test
    void pseudoMixinIsRegistered() throws Exception {
        try (InputStream in = getClass().getClassLoader()
                .getResourceAsStream("fabrolia.common.mixins.json")) {
            assertNotNull(in, "fabrolia.common.mixins.json");
            String json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(json.contains("\"carpet.CarpetThreadValueBlockingWaitMixin\""));
        }
    }

    @Test
    void pseudoMixinGuardsBothTypedBlockingEntrypointsAtHead() throws Exception {
        ClassNode mixin = readClass(MIXIN);
        assertTrue(hasAnnotation(mixin, "Lorg/spongepowered/asm/mixin/Pseudo;"));
        AnnotationNode target = annotation(mixin, "Lorg/spongepowered/asm/mixin/Mixin;");
        assertEquals(List.of("carpet.script.value.ThreadValue"),
                annotationValueNonNull(target, "targets"));
        assertEquals(Boolean.FALSE, annotationValueNonNull(target, "remap"));

        assertHeadGuard(mixin, "fabrolia$guardJoin",
                "join()" + CARPET_VALUE, "Carpet ThreadValue.join()");
        assertHeadGuard(mixin, "fabrolia$guardAwait",
                "next()" + CARPET_VALUE, "Carpet ThreadValue.next()/task_await");
    }

    @Test
    void exactCarpetArtifactRetainsTheAuditedWaitDescriptorsAndBridge() throws Exception {
        try (ZipFile zip = AuditedCarpet.open()) {
            ClassNode threadValue = readJarClass(zip, THREAD_VALUE);
            MethodNode join = method(threadValue, "join", "()" + CARPET_VALUE);
            MethodNode next = method(threadValue, "next", "()" + CARPET_VALUE);
            MethodNode bridge = method(threadValue, "next", "()Ljava/lang/Object;");

            assertPublicInstance(join);
            assertPublicInstance(next);
            assertEquals(1, callCount(join, "java/util/concurrent/CompletableFuture", "get", "()Ljava/lang/Object;"));
            assertEquals(0, callCount(join, "java/util/concurrent/CompletableFuture", "getNow", "(Ljava/lang/Object;)Ljava/lang/Object;"));
            assertEquals(1, callCount(next, "java/util/Deque", "wait", "(J)V"));

            assertTrue((bridge.access & Opcodes.ACC_PUBLIC) != 0);
            assertTrue((bridge.access & Opcodes.ACC_BRIDGE) != 0);
            assertTrue((bridge.access & Opcodes.ACC_SYNTHETIC) != 0);
            assertEquals(1, callCount(bridge, THREAD_VALUE, "next", "()" + CARPET_VALUE),
                    "the iterator bridge must continue through the one guarded typed method");
            assertEquals(0, callCount(bridge, "java/util/Deque", "wait", "(J)V"),
                    "guarding the bridge too would double-check one iterator call");
        }
    }

    private static void assertHeadGuard(ClassNode mixin, String handlerName,
                                        String targetMethod, String operation) {
        MethodNode handler = method(mixin, handlerName, "(L" + CALLBACK + ";)V");
        assertEquals(Opcodes.ACC_PRIVATE, handler.access
                        & (Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED | Opcodes.ACC_PRIVATE));
        assertFalse((handler.access & Opcodes.ACC_STATIC) != 0);

        AnnotationNode inject = annotation(handler,
                "Lorg/spongepowered/asm/mixin/injection/Inject;");
        assertEquals(List.of(targetMethod), annotationValueNonNull(inject, "method"));
        assertEquals(Boolean.FALSE, annotationValueNonNull(inject, "remap"));
        assertEquals(1, annotationValueNonNull(inject, "require"));
        assertEquals(1, annotationValueNonNull(inject, "allow"));
        assertEquals(null, annotationValueNonNull(inject, "cancellable"),
                "a returning guard must fall through to Carpet's original exactly once");

        AnnotationNode at = firstNestedAnnotation(inject, "at");
        assertEquals("HEAD", annotationValueNonNull(at, "value"),
                "a rejected wait must fail before any Carpet instruction executes");
        assertEquals(1, callCount(handler, GUARD, GUARD_METHOD, GUARD_DESC));
        assertEquals(List.of(operation), stringConstants(handler));
        assertTrue(handler.tryCatchBlocks.isEmpty(),
                "the selected failure must escape; the adapter may not suppress it");
        assertEquals(0, opcodeCount(handler, Opcodes.ATHROW),
                "the guard is the sole failure selector");
        assertEquals(0, branchCount(handler),
                "the adapter may not retry, defer, replay, or skip a permitted original");
        assertEquals(1, opcodeCount(handler, Opcodes.RETURN));
    }

    private static void assertPublicInstance(MethodNode method) {
        assertTrue((method.access & Opcodes.ACC_PUBLIC) != 0);
        assertFalse((method.access & Opcodes.ACC_STATIC) != 0);
    }

    private static int branchCount(MethodNode method) {
        int count = 0;
        for (AbstractInsnNode instruction : method.instructions) {
            int opcode = instruction.getOpcode();
            if ((opcode >= Opcodes.IFEQ && opcode <= Opcodes.JSR)
                    || opcode == Opcodes.IFNULL || opcode == Opcodes.IFNONNULL
                    || opcode == Opcodes.TABLESWITCH || opcode == Opcodes.LOOKUPSWITCH) {
                count++;
            }
        }
        return count;
    }

    private static List<String> stringConstants(MethodNode method) {
        return method.instructions.iterator().hasNext()
                ? java.util.stream.StreamSupport.stream(
                        java.util.Spliterators.spliteratorUnknownSize(
                                method.instructions.iterator(), 0), false)
                        .filter(LdcInsnNode.class::isInstance)
                        .map(LdcInsnNode.class::cast)
                        .map(instruction -> instruction.cst)
                        .filter(String.class::isInstance)
                        .map(String.class::cast)
                        .toList()
                : List.of();
    }
}
