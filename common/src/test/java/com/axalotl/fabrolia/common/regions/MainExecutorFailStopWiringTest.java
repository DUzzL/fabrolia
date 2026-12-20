package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.mixin.server.MinecraftServerMixin;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.thread.BlockableEventLoop;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.IOException;
import java.util.List;
import com.axalotl.fabrolia.common.testsupport.TestAsm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.annotation;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.annotationValue;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.callCount;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.method;

/** Pins the physical-Main boundary that bypasses vanilla's task catch-and-log. */
class MainExecutorFailStopWiringTest {

    @Test
    void stickyFatalIsCheckedBeforeMinecraftServerPollsAnotherTask() throws Exception {
        MethodNode hook = method(TestAsm.readClass(MinecraftServerMixin.class, ClassReader.SKIP_FRAMES),
                "fabrolia$failStopBeforeNextMainTask",
                "(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfoReturnable;)V");
        AnnotationNode inject = annotation(hook,
                "Lorg/spongepowered/asm/mixin/injection/Inject;");

        assertNotNull(inject);
        assertEquals(List.of("pollTask()Z"), annotationValue(inject, "method"));
        assertEquals(1, annotationValue(inject, "require"));
        Object rawAt = annotationValue(inject, "at");
        AnnotationNode at = rawAt instanceof List<?> values
                ? (AnnotationNode) values.getFirst()
                : (AnnotationNode) rawAt;
        assertNotNull(at);
        assertEquals("HEAD", annotationValue(at, "value"));
        assertEquals(1, callCount(hook, RegionScheduler.class, "throwWorkerFailureIfAny"));
    }

    @Test
    void vanillaDrainDispatchesThroughTheOverriddenPollBoundary() throws Exception {
        ClassNode server = TestAsm.readClass(MinecraftServer.class, ClassReader.SKIP_FRAMES);
        MethodNode serverPoll = method(server, "pollTask", "()Z");
        assertTrue((serverPoll.access & Opcodes.ACC_STATIC) == 0);

        MethodNode runAll = method(TestAsm.readClass(BlockableEventLoop.class, ClassReader.SKIP_FRAMES), "runAllTasks", "()V");
        assertEquals(1, callCount(runAll, BlockableEventLoop.class, "pollTask"));
    }
}
