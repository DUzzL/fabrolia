package com.axalotl.fabrolia.common.compat;

import com.axalotl.fabrolia.common.testsupport.TestAsm;
import com.axalotl.fabrolia.common.testsupport.TestSources;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@link ForeignTickHandlers}: handlers of other mods in the tick methods run between the two ends of a window. */
final class ForeignTickHandlersTest {

    private static final String SERVER = "net.minecraft.server.MinecraftServer";

    /** What Mixin leaves behind: vanilla's method calls the handlers that mixins merged into its class. */
    public static final class Ticker implements Runnable {
        public static final List<Object> LOG = new ArrayList<>();
        public static RuntimeException failure;

        @Override
        public void run() {
            tickServer(() -> true);
        }

        public void tickServer(BooleanSupplier haveTime) {
            CallbackInfo info = new CallbackInfo("tickServer", false);
            handler$zza000$foreign$start(haveTime, info);
            handler$zzb000$foreign$locals(info, 7L, 2.5, "text", (byte) 3);
            handler$zzc000$fabrolia$own(info);
            LOG.add("vanilla " + redirect$zzd000$foreign$value(info));
        }

        public void other() {
            handler$zze000$foreign$elsewhere(new CallbackInfo("other", false));
        }

        private void handler$zza000$foreign$start(BooleanSupplier haveTime, CallbackInfo info) {
            LOG.add("start " + haveTime.getAsBoolean() + " " + info.getId());
        }

        protected void handler$zzb000$foreign$locals(CallbackInfo info, long a, double b, String c, byte d) {
            LOG.add("locals " + a + " " + b + " " + c + " " + d);
            if (failure != null) throw failure;
        }

        private void handler$zzc000$fabrolia$own(CallbackInfo info) {
            LOG.add("own");
        }

        private int redirect$zzd000$foreign$value(CallbackInfo info) {
            return 5;
        }

        private void handler$zze000$foreign$elsewhere(CallbackInfo info) {
            LOG.add("elsewhere");
        }
    }

    @Test
    void everyForeignHandlerOfATickMethodGetsAWindow() throws Exception {
        ClassNode node = merged();
        assertEquals(List.of("example.foreignmod.mixin.ServerMixin.start", "example.foreignmod.mixin.ServerMixin.locals"),
                ForeignTickHandlers.apply(SERVER, node));

        MethodNode start = method(node, "handler$zza000$foreign$start");
        assertEquals(List.of("enter", "handler$zza000$foreign$start$body", "exit", "exitAfter"), calls(start));
        assertEquals(method(node, "handler$zza000$foreign$start$body").access, start.access);
        assertEquals(List.of(), calls(method(node, "handler$zzc000$fabrolia$own")).stream()
                .filter(name -> name.startsWith("e")).toList(), "Fabrolia's own handlers know what they do");
        int methods = node.methods.size();
        assertEquals(List.of(), ForeignTickHandlers.apply(SERVER, node), "a second pass finds nothing to do");
        assertEquals(methods, node.methods.size());
    }

    @Test
    void theHandlerRunsAsBefore() throws Exception {
        ClassNode node = merged();
        ForeignTickHandlers.apply(SERVER, node);
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        node.accept(writer);
        byte[] bytes = writer.toByteArray();
        Class<?> type = new ClassLoader(getClass().getClassLoader()) {
            Class<?> define() {
                return defineClass(Ticker.class.getName(), bytes, 0, bytes.length);
            }
        }.define();
        @SuppressWarnings("unchecked")
        List<Object> log = (List<Object>) type.getField("LOG").get(null);
        Runnable ticker = (Runnable) type.getConstructor().newInstance();

        ticker.run();
        assertEquals(List.of("start true tickServer", "locals 7 2.5 text 3", "own", "vanilla 5"), log);

        log.clear();
        RuntimeException failure = new IllegalStateException("the mod's own");
        type.getField("failure").set(null, failure);
        assertSame(failure, assertThrows(IllegalStateException.class, ticker::run));
        assertEquals(List.of("start true tickServer", "locals 7 2.5 text 3"), log);
    }

    @Test
    void onlyAnInjectedCallbackInsideChunkSelectionRequiresAnOrderedTick() throws Exception {
        ClassNode node = merged();
        org.junit.jupiter.api.Assertions.assertNull(ForeignTickHandlers.randomTickHook(node));
        method(node, "other").name = "tickChunk";
        assertEquals("example.foreignmod.mixin.ServerMixin", ForeignTickHandlers.randomTickHook(node));
    }

    @Test
    void otherClassesAreLeftAlone() throws Exception {
        assertEquals(List.of(), ForeignTickHandlers.apply("net.minecraft.world.level.Level", merged()));
    }

    /** After the last mixin of the class, or a handler that comes later would be missed. */
    @Test
    void thePluginLooksAtTheFinishedClass() throws Exception {
        String plugin = TestSources.fabroliaSource("common/mixin/utils/SynchronisePlugin.java");
        String after = TestSources.section(plugin, "public void postApply(", "\n    }\n");
        assertTrue(after.contains("ForeignTickHandlers.apply(targetClassName, targetClass)"));
        String mixins = TestSources.resourceOrThrow("fabrolia.common.mixins.json");
        assertTrue(mixins.contains("\"server.MinecraftServerMixin\"") && mixins.contains("\"world.ServerLevelMixin\""));
    }

    private static ClassNode merged() throws Exception {
        ClassNode node = TestAsm.readClass(TestAsm.readClassBytes(Ticker.class));
        for (MethodNode method : node.methods) {
            if (!method.name.contains("$zz")) continue;
            method.visitAnnotation("Lorg/spongepowered/asm/mixin/transformer/meta/MixinMerged;", true).visit("mixin",
                    method.name.contains("$fabrolia$") ? "com.axalotl.fabrolia.common.mixin.server.MinecraftServerMixin"
                            : "example.foreignmod.mixin.ServerMixin");
        }
        return node;
    }

    private static MethodNode method(ClassNode node, String name) {
        return node.methods.stream().filter(method -> method.name.equals(name)).findFirst().orElseThrow();
    }

    private static List<String> calls(MethodNode method) {
        List<String> calls = new ArrayList<>();
        for (AbstractInsnNode instruction : method.instructions) {
            if (instruction instanceof MethodInsnNode call) calls.add(call.name);
        }
        return calls;
    }
}
