package com.axalotl.fabrolia.common.mixin.collective;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Wiring proof for the per-thread redirect of Collective's death-drop capture. */
class CollectiveDeathDropCaptureMixinTest {

    private static final String MIXIN =
            "com/axalotl/fabrolia/common/mixin/collective/CollectiveDeathDropCaptureMixin";
    private static final String EVENTS = "com/natamus/collective/fabric/events/CollectiveFabricEvents";
    private static final String STACK = "livingEntitiesDroppingLoot";
    private static final String STACK_DESC = "Ljava/util/ArrayDeque;";
    private static final String DROPS = "capturedDeathDrops";
    private static final String DROPS_DESC = "Ljava/util/WeakHashMap;";
    private static final List<String> CAPTURE_METHODS = List.of(
            "onLivingEntityStartsDroppingLoot(Lnet/minecraft/world/entity/LivingEntity;)V",
            "onLivingEntityStopsDroppingLoot(Lnet/minecraft/world/entity/LivingEntity;)Ljava/util/List;",
            "onEntityAddedToLevel(Lnet/minecraft/world/entity/Entity;)V");

    @Test
    void pseudoMixinIsRegistered() throws Exception {
        try (InputStream in = getClass().getClassLoader()
                .getResourceAsStream("fabrolia.common.mixins.json")) {
            assertNotNull(in, "fabrolia.common.mixins.json");
            String json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(json.contains("\"collective.CollectiveDeathDropCaptureMixin\""));
        }
    }

    @Test
    void bothSharedCollectionsAreRedirectedToThreadLocalsInEveryCaptureMethod() throws Exception {
        ClassNode mixin = readClass(MIXIN);
        assertNotNull(annotation(mixin.visibleAnnotations, mixin.invisibleAnnotations,
                "Lorg/spongepowered/asm/mixin/Pseudo;"), "Collective is optional");
        AnnotationNode target = annotation(mixin.visibleAnnotations, mixin.invisibleAnnotations,
                "Lorg/spongepowered/asm/mixin/Mixin;");
        assertEquals(List.of(EVENTS.replace('/', '.')), annotationValue(target, "targets"));
        assertEquals(Boolean.FALSE, annotationValue(target, "remap"));

        assertThreadLocalRedirect(mixin, "fabrolia$threadDroppingLoot", STACK, STACK_DESC,
                "fabrolia$droppingLoot");
        assertThreadLocalRedirect(mixin, "fabrolia$threadCapturedDrops", DROPS, DROPS_DESC,
                "fabrolia$capturedDrops");
    }

    /**
     * The redirect counts are exact for the audited artifact: every read of the two
     * fields is in one of the three redirected methods.
     */
    @Test
    void auditedCollectiveArtifactReadsTheFieldsOnlyInTheRedirectedMethods() throws Exception {
        Path artifact = collectiveArtifact();
        Assumptions.assumeTrue(artifact != null,
                "the Collective artifact is optional outside a bench workspace");
        try (ZipFile zip = new ZipFile(artifact.toFile())) {
            ZipEntry entry = zip.getEntry(EVENTS + ".class");
            assertNotNull(entry, "missing Collective class " + EVENTS);
            ClassNode events;
            try (InputStream in = zip.getInputStream(entry)) {
                events = readClass(in.readAllBytes());
            }
            for (String field : List.of(STACK, DROPS)) {
                int redirected = 0;
                int elsewhere = 0;
                for (MethodNode method : events.methods) {
                    int reads = staticReads(method, field);
                    if (CAPTURE_METHODS.contains(method.name + method.desc)) {
                        assertEquals(1, reads, method.name + " reads " + field + " exactly once");
                        redirected += reads;
                    } else {
                        elsewhere += reads;
                    }
                }
                assertEquals(3, redirected, "require = 3, allow = 3 for " + field);
                assertEquals(0, elsewhere,
                        "a read outside the redirected methods would use the shared " + field);
            }
        }
    }

    private static void assertThreadLocalRedirect(ClassNode mixin, String handlerName,
                                                  String field, String fieldDesc, String threadLocal) {
        MethodNode handler = mixin.methods.stream()
                .filter(candidate -> handlerName.equals(candidate.name)
                        && ("()" + fieldDesc).equals(candidate.desc))
                .findFirst().orElseThrow(() -> new AssertionError("missing " + handlerName));
        assertEquals(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, handler.access
                & (Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED | Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC));

        AnnotationNode redirect = annotation(handler.visibleAnnotations, handler.invisibleAnnotations,
                "Lorg/spongepowered/asm/mixin/injection/Redirect;");
        assertEquals(CAPTURE_METHODS, annotationValue(redirect, "method"));
        assertEquals(3, annotationValue(redirect, "require"),
                "a Collective without one of the three reads must fail at class load");
        assertEquals(3, annotationValue(redirect, "allow"));
        assertEquals(Boolean.FALSE, annotationValue(redirect, "remap"));

        // ASM hands a nested annotation over directly or as a one-element list.
        Object nested = annotationValue(redirect, "at");
        AnnotationNode at = nested instanceof List<?> list
                ? (AnnotationNode) list.getFirst() : (AnnotationNode) nested;
        assertEquals("FIELD", annotationValue(at, "value"));
        assertEquals("L" + EVENTS + ";" + field + ":" + fieldDesc, annotationValue(at, "target"));
        assertEquals(Opcodes.GETSTATIC, annotationValue(at, "opcode"));

        // The handler returns this thread's collection and nothing else.
        int threadLocalReads = 0;
        for (AbstractInsnNode instruction : handler.instructions) {
            if (instruction instanceof FieldInsnNode read) {
                assertEquals(Opcodes.GETSTATIC, read.getOpcode());
                assertEquals(MIXIN, read.owner);
                assertEquals(threadLocal, read.name);
                assertEquals("Ljava/lang/ThreadLocal;", read.desc);
                threadLocalReads++;
            }
        }
        assertEquals(1, threadLocalReads);
    }

    private static int staticReads(MethodNode method, String field) {
        int count = 0;
        for (AbstractInsnNode instruction : method.instructions) {
            if (instruction instanceof FieldInsnNode read && read.getOpcode() == Opcodes.GETSTATIC
                    && EVENTS.equals(read.owner) && field.equals(read.name)) {
                count++;
            }
        }
        return count;
    }

    private static Path collectiveArtifact() {
        String configured = System.getProperty("fabrolia.collectiveArtifact");
        if (configured != null && !configured.isBlank()) {
            Path path = Path.of(configured).toAbsolutePath().normalize();
            return Files.isRegularFile(path) ? path : null;
        }
        List<Path> candidates = List.of(
                Path.of("build/bench/dl/collective-26.3.0-8.86.jar"),
                Path.of("../build/bench/dl/collective-26.3.0-8.86.jar"));
        return candidates.stream().map(path -> path.toAbsolutePath().normalize())
                .filter(Files::isRegularFile).findFirst().orElse(null);
    }

    private static ClassNode readClass(String internalName) throws Exception {
        try (InputStream in = CollectiveDeathDropCaptureMixinTest.class.getClassLoader()
                .getResourceAsStream(internalName + ".class")) {
            assertNotNull(in, "missing class " + internalName);
            return readClass(in.readAllBytes());
        }
    }

    private static ClassNode readClass(byte[] bytes) {
        ClassNode node = new ClassNode();
        new ClassReader(bytes).accept(node, 0);
        return node;
    }

    private static AnnotationNode annotation(List<AnnotationNode> visible, List<AnnotationNode> invisible,
                                             String desc) {
        for (List<AnnotationNode> annotations : java.util.Arrays.asList(visible, invisible)) {
            if (annotations == null) continue;
            for (AnnotationNode candidate : annotations) {
                if (desc.equals(candidate.desc)) return candidate;
            }
        }
        return null;
    }

    private static Object annotationValue(AnnotationNode annotation, String name) {
        assertNotNull(annotation, "missing annotation for " + name);
        if (annotation.values == null) return null;
        for (int i = 0; i < annotation.values.size(); i += 2) {
            if (name.equals(annotation.values.get(i))) return annotation.values.get(i + 1);
        }
        return null;
    }
}
