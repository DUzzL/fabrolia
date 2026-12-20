package com.axalotl.fabrolia.common.mixin.c2me;

import com.axalotl.fabrolia.common.mixin.utils.MixinCanceller;
import com.axalotl.fabrolia.common.regions.RegionalPlayerEntityTicksV2;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.annotation;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.annotationValue;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.assertMixinTarget;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.atAnnotation;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.callCount;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.callIndex;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.method;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.readClass;
import static com.axalotl.fabrolia.common.testsupport.TestSources.occurrences;

/**
 * Pins the C2ME entity-id wrapper we replace, the vanilla entity-id collision
 * seam, and the packaged Fabrolia compatibility pair.
 */
class C2meServerLevelActorThreadWiringTest {

    private static final String UPSTREAM_MIXIN =
            "com.ishland.c2me.fixes.worldgen.threading_issues.mixin.threading.MixinServerWorld";
    private static final String UPSTREAM_HANDLER_DESC =
            "(Lnet/minecraft/server/level/ServerChunkCache;I"
                    + "Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;)Z";
    private static final String CHUNK_SOURCE =
            "net/minecraft/server/level/ServerChunkCache";
    private static final String COLLISION_DESC = "(I)Z";
    private static final String THREAD_DESC = "()Ljava/lang/Thread;";

    @Test
    void vanilla262RetainsExactlyOneEntityIdCollisionSeam() throws Exception {
        ClassNode level = readClass(net.minecraft.server.level.ServerLevel.class);
        MethodNode nextId = method(level, "getNextEntityId", "()I");
        assertEquals(1, callCount(nextId, CHUNK_SOURCE, "hasEntityWithId", COLLISION_DESC),
                "the exact vanilla seam must neither disappear nor become ambiguous");
    }

    @Test
    void replacementReproducesThePhysicalBranch() throws Exception {
        ClassNode accessor = readClass(FabroliaC2meLevelThreadAccessor.class);
        assertMixinTarget(accessor, "Lnet/minecraft/world/level/Level;");
        MethodNode physicalThread = method(accessor,
                "fabrolia$getPhysicalLevelThread", THREAD_DESC);
        assertTrue((physicalThread.access & Opcodes.ACC_ABSTRACT) != 0);
        AnnotationNode accessorAnnotation = annotation(physicalThread,
                "Lorg/spongepowered/asm/mixin/gen/Accessor;");
        assertNotNull(accessorAnnotation);
        assertEquals("thread", annotationValue(accessorAnnotation, "value"));

        ClassNode replacement = readClass(FabroliaC2meServerLevelActorThreadMixin.class);
        assertMixinTarget(replacement, "Lnet/minecraft/server/level/ServerLevel;");
        MethodNode handler = method(replacement,
                "fabrolia$c2meActorAwareEntityIdCollisionCheck", UPSTREAM_HANDLER_DESC);
        AnnotationNode wrap = annotation(handler,
                "Lcom/llamalad7/mixinextras/injector/wrapoperation/WrapOperation;");
        assertNotNull(wrap);
        assertSelector(wrap, "getNextEntityId()I");
        assertEquals(1, annotationValue(wrap, "require"));
        assertEquals(1, annotationValue(wrap, "allow"));
        AnnotationNode at = atAnnotation(wrap);
        assertEquals("INVOKE", annotationValue(at, "value"));
        assertEquals("Lnet/minecraft/server/level/ServerChunkCache;hasEntityWithId(I)Z",
                annotationValue(at, "target"));

        assertEquals(1, callCount(handler, internal(FabroliaC2meLevelThreadAccessor.class),
                "fabrolia$getPhysicalLevelThread", THREAD_DESC));
        assertEquals(1, callCount(handler, "java/lang/Thread", "currentThread", THREAD_DESC));
        assertEquals(0, callCount(handler, internal(RegionalPlayerEntityTicksV2.class),
                "inExactPlayerActor", "()Z"));
        assertEquals(1, callCount(handler,
                "com/llamalad7/mixinextras/injector/wrapoperation/Operation",
                "call", "([Ljava/lang/Object;)Ljava/lang/Object;"));

        int physical = callIndex(handler, internal(FabroliaC2meLevelThreadAccessor.class),
                "fabrolia$getPhysicalLevelThread", THREAD_DESC);
        int current = callIndex(handler, "java/lang/Thread", "currentThread", THREAD_DESC);
        int original = callIndex(handler,
                "com/llamalad7/mixinextras/injector/wrapoperation/Operation",
                "call", "([Ljava/lang/Object;)Ljava/lang/Object;");
        assertTrue(physical >= 0 && current > physical && original > current,
                "the physical comparison must precede the original call");
        assertEquals(0, c2meTypeReferenceCount(accessor) + c2meTypeReferenceCount(replacement),
                "the replacement must not link against C2ME implementation/accessor types");
    }

    @Test
    void cancellationAndRegistrationAreExactAndC2meGated() throws Exception {
        String accessorShort = "c2me.FabroliaC2meLevelThreadAccessor";
        String wrapperShort = "c2me.FabroliaC2meServerLevelActorThreadMixin";
        try (InputStream input = getClass().getClassLoader()
                .getResourceAsStream("fabrolia.common.mixins.json")) {
            assertNotNull(input);
            String config = new String(input.readAllBytes(), StandardCharsets.UTF_8);
            assertEquals(1, occurrences(config, "\"" + accessorShort + "\""));
            assertEquals(1, occurrences(config, "\"" + wrapperShort + "\""));
        }

        String prefix = "com.axalotl.fabrolia.common.mixin.";
        List<String> levelTarget = List.of("net.minecraft.world.level.Level");
        List<String> serverLevelTarget = List.of("net.minecraft.server.level.ServerLevel");
        MixinCanceller absent = new MixinCanceller();
        assertTrue(absent.shouldCancel(levelTarget, prefix + accessorShort));
        assertTrue(absent.shouldCancel(serverLevelTarget, prefix + wrapperShort));

        MixinCanceller present = new MixinCanceller();
        assertTrue(present.shouldCancel(serverLevelTarget, UPSTREAM_MIXIN),
                "the audited upstream provider must be replaced, not stacked");
        assertFalse(present.shouldCancel(levelTarget, prefix + accessorShort));
        assertFalse(present.shouldCancel(serverLevelTarget, prefix + wrapperShort));
        assertFalse(present.shouldCancel(serverLevelTarget, UPSTREAM_MIXIN + "Extra"),
                "the cancellation must not expand by prefix/suffix");
        assertFalse(present.shouldCancel(serverLevelTarget,
                "com.ishland.c2me.opts.scheduling.mixin.shutdown.MixinServerWorld"),
                "unrelated C2ME ServerLevel mixins must remain active");
    }

    private static int c2meTypeReferenceCount(ClassNode type) {
        int count = type.name.contains("com/ishland/c2me/") ? 1 : 0;
        if (type.superName != null && type.superName.contains("com/ishland/c2me/")) count++;
        for (String iface : type.interfaces) {
            if (iface.contains("com/ishland/c2me/")) count++;
        }
        for (MethodNode method : type.methods) {
            if (method.desc.contains("com/ishland/c2me/")) count++;
            for (AbstractInsnNode instruction : method.instructions) {
                if (instruction instanceof MethodInsnNode call
                        && (call.owner.contains("com/ishland/c2me/")
                        || call.desc.contains("com/ishland/c2me/"))) count++;
            }
        }
        return count;
    }

    private static void assertSelector(AnnotationNode injector, String expected) {
        Object selector = annotationValue(injector, "method");
        if (selector instanceof List<?> list) assertEquals(List.of(expected), list);
        else assertEquals(expected, selector);
    }

    private static String internal(Class<?> type) {
        return type.getName().replace('.', '/');
    }
}
