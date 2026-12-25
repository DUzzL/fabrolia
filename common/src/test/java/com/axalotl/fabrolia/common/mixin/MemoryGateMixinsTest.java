package com.axalotl.fabrolia.common.mixin;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.util.Set;
import java.util.function.BiFunction;

/** Runs the brain gate mixins on the real BehaviorBuilder, OneShot, Behavior and Brain. */
class MemoryGateMixinsTest {
    private static Class<?> cases;

    @BeforeAll
    static void loadCases() throws Exception {
        // Everything that touches Minecraft classes has to see this loader's copies.
        var loader = new SharedReadMixinsTest.TransformingLoader(
                "com.axalotl.fabrolia.common.mixin.MemoryGateCases",
                "com.axalotl.fabrolia.common.utils.",
                "com.axalotl.fabrolia.common.regions.CopperContainerFootprint",
                "com.axalotl.fabrolia.api.");
        var bootstrap = loader.loadClass(SharedReadMixinLauncher.class.getName())
                .getDeclaredMethod("bootstrap", ClassLoader.class, Set.class);
        bootstrap.setAccessible(true);
        @SuppressWarnings("unchecked")
        var transformer = (BiFunction<String, byte[], byte[]>) bootstrap.invoke(null, loader, Set.of(
                "entity.behavior.BehaviorBuilderShapeMixin",
                "entity.behavior.BehaviorBuilderInstanceShapeMixin",
                "entity.behavior.BehaviorMemoryGateMixin",
                "entity.behavior.OneShotMemoryGateMixin",
                "entity.BrainMixin",
                "entity.MemoryModuleTypeMixin"));
        loader.transformer = transformer;
        cases = loader.loadClass("com.axalotl.fabrolia.common.mixin.MemoryGateCases");
    }

    @Test void gatedOneShotsDoWhatTheirTriggersDoInEveryMemoryState() throws Throwable { run("declarative"); }
    @Test void gatesFollowSetExpiryEraseClearAndReload() throws Throwable { run("lifecycle"); }
    @Test void behaviorEntryConditionsAnswerLikeCheckMemory() throws Throwable { run("behaviorEntry"); }

    private static void run(String name) throws Throwable {
        var thread = Thread.currentThread();
        ClassLoader previous = thread.getContextClassLoader();
        thread.setContextClassLoader(cases.getClassLoader());
        try {
            var method = cases.getDeclaredMethod(name);
            method.setAccessible(true);
            method.invoke(null);
        } catch (InvocationTargetException failure) {
            throw failure.getCause();
        } finally {
            thread.setContextClassLoader(previous);
        }
    }
}
