package com.axalotl.fabrolia.common.regions;

import net.minecraft.util.thread.BlockableEventLoop;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import com.axalotl.fabrolia.common.testsupport.TestAsm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.annotation;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.annotationValues;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.callCount;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.callIndex;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.fieldCount;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.opcodeCount;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.requireAnnotation;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.typeCount;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.uniqueMethod;

/** Pins vanilla's task calls, what an island's tick does with them, and the guard's complete causal proof. */
final class RegionMainBlockingWaitGuardWiringTest {
    private static final String MIXIN =
            "com/axalotl/fabrolia/common/mixin/server/BlockableEventLoopMixin";
    private static final String TASKS =
            "com/axalotl/fabrolia/common/regions/IslandServerTasks";
    private static final String GUARD =
            "com/axalotl/fabrolia/common/regions/RegionMainBlockingWaitGuard";
    private static final String SCHEDULER =
            "com/axalotl/fabrolia/common/regions/RegionScheduler";
    private static final String POOL =
            "com/axalotl/fabrolia/common/regions/RegionWorkerPool";
    private static final String MINECRAFT_SERVER =
            "net/minecraft/server/MinecraftServer";

    @Test
    void theServerTaskMixinIsRegistered() throws Exception {
        try (InputStream input = RegionMainBlockingWaitGuardWiringTest.class
                .getClassLoader().getResourceAsStream("fabrolia.common.mixins.json")) {
            assertNotNull(input, "fabrolia.common.mixins.json");
            String json = new String(input.readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(json.contains("\"server.BlockableEventLoopMixin\""));
        }
    }

    @Test
    void vanilla262DeclaresTheOneRunnableBlockingWaitOnBlockableEventLoop()
            throws Exception {
        ClassNode loop = TestAsm.readClass(BlockableEventLoop.class, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        MethodNode executeBlocking = uniqueMethod(
                loop, "executeBlocking", "(Ljava/lang/Runnable;)V");
        int sameThread = callIndex(executeBlocking, loop.name,
                "isSameThread", "()Z");
        int submit = callIndex(executeBlocking, loop.name,
                "submitAsync",
                "(Ljava/lang/Runnable;)Ljava/util/concurrent/CompletableFuture;");
        int join = callIndex(executeBlocking, "java/util/concurrent/CompletableFuture",
                "join", "()Ljava/lang/Object;");
        int direct = callIndex(executeBlocking, "java/lang/Runnable",
                "run", "()V");
        assertTrue(sameThread >= 0 && submit > sameThread && join > submit
                        && direct > join,
                "vanilla must retain its off-thread submit/join and same-thread direct branch");
        assertEquals(1, callCount(executeBlocking, loop.name, "isSameThread", "()Z"));
        assertEquals(1, callCount(executeBlocking, loop.name, "submitAsync", "(Ljava/lang/Runnable;)Ljava/util/concurrent/CompletableFuture;"));
        assertEquals(1, callCount(executeBlocking, "java/util/concurrent/CompletableFuture", "join", "()Ljava/lang/Object;"));
        assertEquals(1, callCount(executeBlocking, "java/lang/Runnable", "run", "()V"));
        assertEquals(0, executeBlocking.access & Opcodes.ACC_SYNCHRONIZED);
        assertEquals(0, opcodeCount(executeBlocking, Opcodes.MONITORENTER)
                + opcodeCount(executeBlocking, Opcodes.MONITOREXIT));
    }

    /** What an island's tick repeats: on the server thread these calls run the task before they return. */
    @Test
    void vanillaRunsATaskOfTheServerThreadInsideTheCall() throws Exception {
        ClassNode loop = TestAsm.readClass(BlockableEventLoop.class, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        MethodNode supplier = uniqueMethod(loop, "submit",
                "(Ljava/util/function/Supplier;)Ljava/util/concurrent/CompletableFuture;");
        MethodNode runnable = uniqueMethod(loop, "submit",
                "(Ljava/lang/Runnable;)Ljava/util/concurrent/CompletableFuture;");
        MethodNode execute = uniqueMethod(loop, "execute", "(Ljava/lang/Runnable;)V");
        for (MethodNode method : List.of(supplier, runnable, execute)) {
            assertEquals(1, callCount(method, loop.name, "scheduleExecutables", "()Z"), method.name + method.desc);
        }
        assertEquals(1, callCount(supplier, "java/util/function/Supplier", "get", "()Ljava/lang/Object;"));
        assertEquals(1, callCount(runnable, "java/lang/Runnable", "run", "()V"));
        assertEquals(1, callCount(execute, loop.name, "doRunTask", "(Ljava/lang/Runnable;)V"));
    }

    @Test
    void anIslandRunsTheTasksItWaitsForItself() throws Exception {
        ClassNode mixin = TestAsm.readClass(MIXIN, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        AnnotationNode target = requireAnnotation(mixin.visibleAnnotations, mixin.invisibleAnnotations, "Lorg/spongepowered/asm/mixin/Mixin;");
        @SuppressWarnings("unchecked")
        List<Type> targets = (List<Type>) annotationValues(target).get("value");
        assertEquals(List.of(Type.getType(BlockableEventLoop.class)), targets);

        Set<String> wrapped = new TreeSet<>();
        for (MethodNode handler : mixin.methods) {
            AnnotationNode wrap = annotation(handler.visibleAnnotations, handler.invisibleAnnotations,
                    "Lcom/llamalad7/mixinextras/injector/wrapmethod/WrapMethod;");
            if (wrap == null) continue;
            @SuppressWarnings("unchecked")
            List<String> methods = (List<String>) annotationValues(wrap).get("method");
            wrapped.addAll(methods);
            assertTrue((handler.access & Opcodes.ACC_PRIVATE) != 0, "mixin handler must remain private");
            assertEquals(1, callCount(handler, TASKS, "runHere", "(Ljava/lang/Object;)Z"), handler.name);
            assertEquals(1, callCount(handler, "com/llamalad7/mixinextras/injector/wrapoperation/Operation",
                    "call", "([Ljava/lang/Object;)Ljava/lang/Object;"), handler.name);
            assertEquals(handler.name.equals("fabrolia$execute") ? 1 : 0,
                    callCount(handler, TASKS, "isAwaited", "(Ljava/lang/Runnable;)Z"),
                    "a task that nobody waits for belongs to the server thread");
        }
        assertEquals(new TreeSet<>(List.of(
                "executeBlocking(Ljava/lang/Runnable;)V",
                "submit(Ljava/util/function/Supplier;)Ljava/util/concurrent/CompletableFuture;",
                "submit(Ljava/lang/Runnable;)Ljava/util/concurrent/CompletableFuture;",
                "execute(Ljava/lang/Runnable;)V")), wrapped);

        MethodNode here = uniqueMethod(TestAsm.readClass(TASKS, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES),
                "runHere", "(Ljava/lang/Object;)Z");
        assertEquals(1, typeCount(here, Opcodes.INSTANCEOF, MINECRAFT_SERVER), "other event loops are not affected");
        assertEquals(1, callCount(here, GUARD, "currentThreadParticipates", "()Z"));
        assertEquals(1, callCount(here, MINECRAFT_SERVER, "isSameThread", "()Z"),
                "the server thread keeps vanilla's inline branch");
    }

    @Test
    void guardPublishesOneExactWinnerAndReadsEveryParticipationWitness()
            throws Exception {
        ClassNode guardClass = TestAsm.readClass(GUARD, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        MethodNode fail = uniqueMethod(guardClass,
                "failIfCurrentThreadParticipates", "(Ljava/lang/String;)V");
        int active = callIndex(fail, SCHEDULER, "isActive", "()Z");
        int classify = callIndex(fail, GUARD,
                "currentThreadParticipates", "()Z");
        int publish = callIndex(fail, SCHEDULER,
                "publishFatalAndSelectWinner",
                "(Ljava/lang/Throwable;)Ljava/lang/Throwable;");
        int rethrow = callIndex(fail,
                "com/axalotl/fabrolia/common/regions/FailStops", "rethrow",
                "(Ljava/lang/Throwable;)V");
        assertTrue(active >= 0 && classify > active && publish > classify
                        && rethrow > publish);
        assertEquals(1, callCount(fail, SCHEDULER, "publishFatalAndSelectWinner", "(Ljava/lang/Throwable;)Ljava/lang/Throwable;"));
        assertEquals(1, typeCount(fail, Opcodes.NEW, "java/lang/IllegalStateException"));
        assertEquals(0, fail.tryCatchBlocks.size(),
                "fatal publication is not a catch-and-continue policy");

        MethodNode classifyMethod = uniqueMethod(guardClass,
                "currentThreadParticipates", "()Z");
        assertEquals(1, fieldCount(classifyMethod, Opcodes.GETFIELD,
                "com/axalotl/fabrolia/common/regions/RegionWorkerThread",
                "currentRegion"));
        assertEquals(1, fieldCount(classifyMethod, Opcodes.GETFIELD,
                "com/axalotl/fabrolia/common/regions/RegionWorkerThread",
                "currentDomain"));
        assertEquals(1, callCount(classifyMethod, POOL, "currentThreadHasLiveCausalStep", "()Z"));
        assertEquals(1, callCount(classifyMethod, SCHEDULER, "currentThreadHoldsLiveIslandClaim", "()Z"));

        MethodNode causal = uniqueMethod(TestAsm.readClass(POOL, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES),
                "currentThreadHasLiveCausalStep", "()Z");
        assertEquals(1, callCount(causal, POOL, "causalStep", "()L" + POOL + "$StepToken;"));
        MethodNode step = uniqueMethod(TestAsm.readClass(POOL, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES),
                "causalStep", "()L" + POOL + "$StepToken;");
        assertEquals(1, fieldCount(step, Opcodes.GETSTATIC, POOL, "CAUSAL_STEP"));
        assertEquals(1, fieldCount(step, Opcodes.GETFIELD,
                "com/axalotl/fabrolia/common/regions/RegionWorkerThread", "causalStep"));
        assertEquals(1, opcodeCount(causal, Opcodes.MONITORENTER),
                "StepToken.active must be validated under its owner lifecycle lock");

        MethodNode claims = uniqueMethod(TestAsm.readClass(SCHEDULER, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES),
                "currentThreadHoldsLiveIslandClaim", "()Z");
        assertEquals(1, fieldCount(claims, Opcodes.GETFIELD,
                "com/axalotl/fabrolia/common/regions/IslandRegistry$PIsland",
                "unitClaim"));
        assertEquals(1, fieldCount(claims, Opcodes.GETFIELD,
                "com/axalotl/fabrolia/common/regions/IslandRegistry$PIsland",
                "claimHolder"));
    }
}
