package com.axalotl.fabrolia.common.compat;

import net.minecraft.server.level.ServerLevel;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.SimpleRemapper;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.FutureTask;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static com.axalotl.fabrolia.common.testsupport.TestAsm.annotation;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.annotationValueNonNull;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.readClass;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModSharedStateTest {

    private static final String MIXIN = "com/axalotl/fabrolia/common/mixin/compat/ModSharedStateMixin";

    // --- the table and its wiring ---

    @Test
    void theMixinTargetsEveryClassOfTheTable() throws Exception {
        ClassNode mixin = readClass(MIXIN);
        AnnotationNode declared = annotation(mixin.visibleAnnotations, mixin.invisibleAnnotations,
                "Lorg/spongepowered/asm/mixin/Mixin;");
        List<?> targets = (List<?>) annotationValueNonNull(declared, "targets");
        assertEquals(new ArrayList<>(ModSharedState.owners()), new ArrayList<>(new TreeSet<>(targets)));
        assertEquals(targets.size(), new HashSet<>(targets).size(), "a target is named once");
        assertNotNull(annotation(mixin.visibleAnnotations, mixin.invisibleAnnotations,
                "Lorg/spongepowered/asm/mixin/Pseudo;"), "the mods are optional");
        try (InputStream in = getClass().getClassLoader().getResourceAsStream("fabrolia.common.mixins.json")) {
            String json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(json.contains("\"compat.ModSharedStateMixin\""));
            assertTrue(json.contains("\"compat.AlternateCurrentWireHandlerMixin\""));
        }
    }

    @Test
    void aClassIsWantedOnlyWithItsModAndItsClass() {
        String owner = "snownee.snow.SnowAccumulation";
        assertTrue(ModSharedState.wants(owner, "snowrealmagic"::equals, name -> true));
        assertFalse(ModSharedState.wants(owner, mod -> false, name -> true));
        assertFalse(ModSharedState.wants(owner, "snowrealmagic"::equals, name -> false));
        // A vanilla class exists; its bytes are not asked for.
        assertTrue(ModSharedState.wants("net.minecraft.server.level.ServerLevel",
                "alternate-current"::equals, name -> false));
        // The field is in the Fabric version of the mod only.
        String block = "net.minecraft.world.level.block.Block";
        assertFalse(ModSharedState.wants(block, "puzzleslib"::equals, name -> true));
        assertTrue(ModSharedState.wants(block, Set.of("puzzleslib", "fabricloader")::contains, name -> true));
    }

    /** Merged by Fabric API into ServerLevel; an update that renames them must not go unnoticed. */
    @Test
    void fabricApiStillHasTheLockedMethods() throws Exception {
        ClassNode mixin = readClass("net/fabricmc/fabric/mixin/lookup/ServerLevelMixin");
        List<String> missing = new ArrayList<>();
        ModSharedState.monitor("fabric_registerCache", "fabric_invalidateCache").apply(mixin, missing);
        assertEquals(List.of(), missing);
    }

    /** Mixins that bring the state into a vanilla class, with the mod whose entries of that class name it. */
    private static final Map<String, List<String>> MERGED = Map.of(
            "eu.pb4.polymer.virtualentity.mixin.ServerPlayNetworkHandlerMixin",
            List.of("net.minecraft.server.network.ServerGamePacketListenerImpl", "polymer-virtual-entity"),
            "eu.pb4.polymer.core.mixin.other.ServerGamePacketListenerImplMixin",
            List.of("net.minecraft.server.network.ServerGamePacketListenerImpl", "polymer-core"),
            "carpet.mixins.ServerGamePacketListenerImpl_scarpetEventsMixin",
            List.of("net.minecraft.server.network.ServerGamePacketListenerImpl", "carpet"),
            "carpet.mixins.RedstoneWireBlock_fastMixin",
            List.of("net.minecraft.world.level.block.RedstoneWireBlock", "carpet"),
            "carpet.mixins.MinecraftServer_scarpetMixin",
            List.of("net.minecraft.server.MinecraftServer", "carpet"),
            "fi.dy.masa.servux.mixin.world.MixinLevel_updateSuppression",
            List.of("net.minecraft.world.level.Level", "servux"));

    /**
     * Applies every entry for a class that comes with the mod itself to that mod's jar.
     * Run with {@code -Pfabrolia.modJars=<directory>[:<directory>]}.
     */
    @Test
    void theTableMatchesTheRealMods() throws Exception {
        String directories = System.getProperty("fabrolia.modJars");
        Assumptions.assumeTrue(directories != null, "the mod jars are optional");
        Map<String, ClassNode> found = new HashMap<>();
        for (String directory : directories.split(File.pathSeparator)) {
            for (File jar : new File(directory).listFiles((dir, name) -> name.endsWith(".jar"))) {
                try (InputStream in = new FileInputStream(jar)) {
                    readClassesOfTheTable(in, jar.getName(), found);
                }
            }
        }
        assertFalse(found.isEmpty(), "no jar of the table in " + directories);
        List<String> problems = new ArrayList<>();
        for (Map.Entry<String, ClassNode> mod : found.entrySet()) {
            String owner = mod.getKey().substring(mod.getKey().lastIndexOf(' ') + 1);
            List<String> merged = MERGED.get(owner);
            Set<ModSharedState.Entry> entries = new HashSet<>(merged == null
                    ? ModSharedState.entries(owner, id -> true)
                    : ModSharedState.entries(merged.get(0), merged.get(1)::equals));
            assertFalse(entries.isEmpty(), owner);
            if (merged != null) {
                writeAccessors(mod.getValue());
            }
            List<String> missing = new ArrayList<>();
            for (ModSharedState.Change change : entries.iterator().next().changes()) {
                change.apply(mod.getValue(), missing);
            }
            if (!missing.isEmpty()) {
                problems.add(mod.getKey() + ": " + missing);
            }
            // The class must still be writable without recomputed maxima or frames.
            ClassWriter writer = new ClassWriter(0);
            mod.getValue().accept(writer);
            writer.toByteArray();
        }
        System.out.println("checked " + new TreeSet<>(found.keySet()));
        assertEquals(List.of(), problems);
    }

    /** Mixin writes the bodies of {@code @Accessor} methods when it merges them. Only for boolean object fields. */
    private static void writeAccessors(ClassNode mixin) {
        for (MethodNode method : mixin.methods) {
            AnnotationNode accessor = annotation(method.visibleAnnotations, method.invisibleAnnotations,
                    "Lorg/spongepowered/asm/mixin/gen/Accessor;");
            boolean read = method.desc.equals("()Z");
            if (accessor == null || (method.access & Opcodes.ACC_ABSTRACT) == 0
                    || !read && !method.desc.equals("(Z)V")) {
                continue;
            }
            method.access &= ~Opcodes.ACC_ABSTRACT;
            method.visitVarInsn(Opcodes.ALOAD, 0);
            if (!read) {
                method.visitVarInsn(Opcodes.ILOAD, 1);
            }
            method.visitFieldInsn(read ? Opcodes.GETFIELD : Opcodes.PUTFIELD, mixin.name,
                    (String) annotationValueNonNull(accessor, "value"), "Z");
            method.visitInsn(read ? Opcodes.IRETURN : Opcodes.RETURN);
            method.visitMaxs(2, 2);
        }
    }

    private static void readClassesOfTheTable(InputStream jar, String name, Map<String, ClassNode> found)
            throws IOException {
        ZipInputStream zip = new ZipInputStream(jar);
        for (ZipEntry entry; (entry = zip.getNextEntry()) != null; ) {
            String file = entry.getName();
            if (file.endsWith(".jar")) {
                readClassesOfTheTable(zip, name + "/" + file.substring(file.lastIndexOf('/') + 1), found);
            } else if (file.endsWith(".class")) {
                String owner = file.substring(0, file.length() - ".class".length()).replace('/', '.');
                if (ModSharedState.owners().contains(owner) || MERGED.containsKey(owner)) {
                    found.put(name + " " + owner, readClass(zip.readAllBytes()));
                }
            }
        }
    }

    // --- the changes, on classes of this test ---

    static class Collections {
        static Map<String, String> registry = new HashMap<>();
        static final Map<String, String> weak = new WeakHashMap<>();
        private final Set<String> names = new HashSet<>();
        private List<String> order;
        private final ConcurrentHashMap<String, String> safe = new ConcurrentHashMap<>();

        Collections(List<String> order) {
            this.order = order;
        }

        Object[] all() {
            return new Object[]{registry, weak, names, order, safe};
        }
    }

    @Test
    void storedCollectionsBecomeConcurrent() throws Exception {
        List<String> missing = new ArrayList<>();
        Class<?> changed = change(Collections.class, missing,
                ModSharedState.shared("registry", "weak", "names", "order", "safe"));
        assertEquals(List.of(), missing);
        var constructor = changed.getDeclaredConstructor(List.class);
        constructor.setAccessible(true);
        List<String> source = new ArrayList<>(List.of("a"));
        Object[] all = (Object[]) invoke(changed, "all", constructor.newInstance(source));

        assertInstanceOf(ConcurrentMap.class, all[0]);
        assertFalse(all[1] instanceof ConcurrentMap, "weak keys have to stay weak");
        assertNotSame(WeakHashMap.class, all[1].getClass(), "but access is locked");
        @SuppressWarnings("unchecked")
        Set<String> names = (Set<String>) all[2];
        names.addAll(List.of("x", "y"));
        var iterator = names.iterator();
        iterator.next();
        iterator.remove();
        names.add("z"); // a change during the iteration does not break it
        while (iterator.hasNext()) {
            iterator.next();
        }
        assertEquals(2, names.size());
        ((List<?>) all[3]).removeFirst();
        assertTrue(source.isEmpty(), "a list keeps its class behind the lock (bounded lists)");
        assertSame(ConcurrentHashMap.class, all[4].getClass());
    }

    static class Lists {
        private final List<String> players = new ArrayList<>(List.of("a", "b"));
        private final Collection<String> displays = new ArrayList<>(List.of("c", "d"));
        private final List<String> waiting = new ArrayList<>();

        Object[] all() {
            return new Object[]{players, displays, waiting};
        }
    }

    @Test
    void aListCanBeRunThroughWhileOthersChangeIt() throws Exception {
        List<String> missing = new ArrayList<>();
        Class<?> changed = change(Lists.class, missing,
                ModSharedState.copyOnWrite("players", "displays"), ModSharedState.handOff("waiting"));
        assertEquals(List.of(), missing);
        var constructor = changed.getDeclaredConstructor();
        constructor.setAccessible(true);
        Object[] all = (Object[]) invoke(changed, "all", constructor.newInstance());
        for (int i = 0; i < 2; i++) {
            @SuppressWarnings("unchecked")
            Collection<String> list = (Collection<String>) all[i];
            for (String element : list) {
                list.remove(element);
                list.add(element + element);
            }
            assertEquals(i == 0 ? List.of("aa", "bb") : List.of("cc", "dd"), new ArrayList<>(list));
        }

        @SuppressWarnings("unchecked")
        List<String> waiting = (List<String>) all[2];
        waiting.add("first");
        waiting.add("second");
        for (String element : waiting) {
            waiting.add("after " + element);
        }
        waiting.clear();
        assertEquals(List.of("after first", "after second"), waiting, "nobody has seen these yet");
        waiting.iterator();
        waiting.clear();
        assertTrue(waiting.isEmpty());
        assertSame(waiting, SharedCollections.handOff(waiting));
    }

    @Test
    void aSharedMapAnswersNullLookupsLikeAPlainMap() {
        Map<String, String> plain = new HashMap<>(Map.of("a", "b"));
        Map<String, String> shared = SharedCollections.sharedMap(plain);
        assertEquals("b", shared.get("a"));
        assertNull(shared.get(null));
        assertFalse(shared.containsKey(null));
        assertEquals("c", shared.getOrDefault(null, "c"));
        assertNull(shared.remove(null));
        assertEquals("b", shared.put("a", null));
        assertNull(shared.get("a"), "an entry without a value reads like none");
        assertFalse(SharedCollections.sharedSet(new HashSet<>()).contains(null));
        assertSame(shared, SharedCollections.sharedMap(shared));
        assertNull(SharedCollections.sharedMap(null));
        assertNull(SharedCollections.sharedSet(null));
        assertNull(SharedCollections.sharedList(null));
    }

    static class Flags {
        static boolean busy = false;
    }

    static class Calls {
        private int[] captured;
        private long begun;
        private int amounts;
        static ArrayDeque<String> stack = new ArrayDeque<>();
        static WeakHashMap<Object, String> loot = new WeakHashMap<>();

        boolean begin(String name) {
            if (Flags.busy) {
                return false;
            }
            Flags.busy = true;
            captured = new int[1];
            begun = Integer.MAX_VALUE + (long) name.length();
            stack.push(name);
            loot.put(this, name);
            return true;
        }

        void add(int amount) {
            amounts++;
            if (captured != null) {
                captured[0] += amount;
            }
        }

        String end() {
            int[] result = captured;
            captured = null;
            Flags.busy = false;
            return stack.pop() + loot.remove(this) + result[0] + " " + (begun - Integer.MAX_VALUE);
        }
    }

    @Test
    void aCallSeesOnlyItsOwnThreadsState() throws Exception {
        String flags = Flags.class.getName().replace('.', '/');
        List<String> missing = new ArrayList<>();
        Class<?> changed = change(Calls.class, missing,
                ModSharedState.perThread("captured", "begun"),
                ModSharedState.perThreadFlag(flags, "busy"),
                ModSharedState.perThreadCollection("stack", "loot"));
        assertEquals(List.of(), missing);
        var constructor = changed.getDeclaredConstructor();
        constructor.setAccessible(true);
        Object calls = constructor.newInstance();

        assertEquals(true, invoke(changed, "begin", calls, "main"));
        invoke(changed, "add", calls, 3);
        // A complete call on another thread, in the middle of this one.
        FutureTask<Object> other = new FutureTask<>(() -> {
            invoke(changed, "add", calls, 100); // nothing was started here
            assertEquals(true, invoke(changed, "begin", calls, "worker"));
            assertEquals(false, invoke(changed, "begin", calls, "nested"));
            invoke(changed, "add", calls, 5);
            return invoke(changed, "end", calls);
        });
        Thread worker = new Thread(other);
        worker.start();
        assertEquals("workerworker5 6", other.get());
        invoke(changed, "add", calls, 4);
        assertEquals("mainmain7 4", invoke(changed, "end", calls));
        invoke(changed, "add", calls, 1);
        assertFalse(Flags.busy, "the mod's own field is not used any more");
    }

    static class Machines {
        static final Map<String, StringBuilder> players = new HashMap<>();

        static StringBuilder player(ServerLevel level, String owner) {
            return players.computeIfAbsent(owner, StringBuilder::new);
        }

        static void unload(ServerLevel level, String owner) {
            players.keySet().removeIf(owner::equals);
        }
    }

    /** What an island gets there: {@code IslandModStateTest}. */
    @Test
    void aMapOfTheIslandsIsStillTheModsOwnOnMain() throws Exception {
        ClassNode node = readClass(Machines.class);
        List<String> missing = new ArrayList<>();
        ModSharedState.shared("players").apply(node, missing);
        ModSharedState.perIslandMap("players").apply(node, missing);
        assertEquals(List.of(), missing);
        List<String> asked = new ArrayList<>();
        for (MethodNode method : node.methods) {
            for (AbstractInsnNode instruction : method.instructions) {
                if (instruction instanceof MethodInsnNode call
                        && call.owner.equals("com/axalotl/fabrolia/common/regions/IslandModState")) {
                    asked.add(method.name + " " + ((LdcInsnNode) call.getPrevious()).cst);
                }
            }
        }
        String name = node.name + ".players";
        assertEquals(List.of("player " + name, "unload " + name), asked);

        Class<?> changed = new ChildFirst(Map.of(Machines.class.getName(), bytes(node)))
                .loadClass(Machines.class.getName());
        Object player = invoke(changed, "player", null, null, "owner");
        assertSame(player, invoke(changed, "player", null, null, "owner"));
        invoke(changed, "unload", null, null, "owner");
        assertNotSame(player, invoke(changed, "player", null, null, "owner"));
    }

    static class App {
        final int[] running = new int[2];
        String log = "";

        String call(String name, long amount, double factor) {
            running[0]++;
            running[1] = Math.max(running[1], running[0]);
            Thread.yield();
            if (name.isEmpty()) {
                throw new IllegalArgumentException("no name");
            }
            running[0]--;
            return log += name + amount + factor;
        }

        static long call(long amount) {
            return amount + 1;
        }

        void call(byte[] data, Runnable inside) {
            inside.run();
        }
    }

    @Test
    void oneThreadAtATimeIsInAnApp() throws Exception {
        List<String> missing = new ArrayList<>();
        Class<?> changed = change(App.class, missing, ModSharedState.turn("call", "gone"));
        assertEquals(List.of("gone()"), missing);
        var constructor = changed.getDeclaredConstructor();
        constructor.setAccessible(true);
        Object app = constructor.newInstance();
        List<Thread> threads = new ArrayList<>();
        List<Throwable> failures = new java.util.concurrent.CopyOnWriteArrayList<>();
        for (int i = 0; i < 4; i++) {
            Thread thread = new Thread(() -> {
                try {
                    for (int round = 0; round < 500; round++) {
                        invoke(changed, "call", app, "a", 1L, 2.0);
                    }
                } catch (Throwable thrown) {
                    failures.add(thrown);
                }
            });
            threads.add(thread);
            thread.start();
        }
        for (Thread thread : threads) {
            thread.join();
        }
        assertEquals(List.of(), failures);
        var running = changed.getDeclaredField("running");
        running.setAccessible(true);
        assertEquals(List.of(0, 1), java.util.Arrays.stream((int[]) running.get(app)).boxed().toList());
        assertEquals(4L, invoke(changed, "call", null, 3L));
        assertEquals(4 * 500 * "a12.0".length() + "b34.5".length(),
                ((String) invoke(changed, "call", app, "b", 3L, 4.5)).length());

        // Inside the call it is this thread's turn, and an exception ends it.
        int[] depth = new int[2];
        invoke(changed, "call", app, new byte[0], (Runnable) () -> {
            depth[0] = SharedTurn.pause();
            SharedTurn.resume(depth[0]);
        });
        assertEquals(1, depth[0]);
        var thrown = org.junit.jupiter.api.Assertions.assertThrows(java.lang.reflect.InvocationTargetException.class,
                () -> invoke(changed, "call", app, "", 1L, 2.0));
        assertEquals("no name", thrown.getCause().getMessage());
        assertEquals(0, SharedTurn.pause());
    }

    static class AsksForTheThread {
        static boolean handler$abc000$somemod$onSwitch(net.minecraft.server.MinecraftServer server) {
            return server.isSameThread();
        }

        static boolean other(net.minecraft.server.MinecraftServer server) {
            return server.isSameThread();
        }
    }

    @Test
    void theNamedMethodsSeeTheServersTick() throws Exception {
        ClassNode node = readClass(AsksForTheThread.class);
        List<String> missing = new ArrayList<>();
        ModSharedState.inServerTick("onSwitch", "gone").apply(node, missing);
        assertEquals(List.of("isSameThread() in gone()"), missing);
        bytes(node);
        for (MethodNode method : node.methods) {
            method.instructions.forEach(instruction -> {
                if (instruction instanceof org.objectweb.asm.tree.MethodInsnNode call
                        && method.name.contains("$onSwitch")) {
                    assertEquals("com/axalotl/fabrolia/common/regions/IslandServerTasks.inServerTick"
                            + "(Lnet/minecraft/server/MinecraftServer;)Z", call.owner + "." + call.name + call.desc);
                } else if (method.name.equals("other")
                        && instruction instanceof org.objectweb.asm.tree.MethodInsnNode call) {
                    assertEquals("isSameThread", call.name);
                }
            });
        }
        assertEquals(boolean.class, com.axalotl.fabrolia.common.regions.IslandServerTasks.class
                .getMethod("inServerTick", net.minecraft.server.MinecraftServer.class).getReturnType());
    }

    public static class Turbo {
        final Wire block;
        int updates;

        public Turbo(Wire block) {
            this.block = block;
        }
    }

    public static class Wire {
        private boolean shouldSignal = true;
        private final Turbo turbo = new Turbo(this);

        void setGivePower(boolean value) {
            this.shouldSignal = value;
        }

        boolean getGivePower() {
            return this.shouldSignal;
        }

        int update() {
            this.turbo.updates++;
            return this.turbo.updates;
        }
    }

    @Test
    void everyThreadUpdatesWiresWithItsOwnHelper() throws Exception {
        List<String> missing = new ArrayList<>();
        ClassNode node = readClass(Wire.class);
        for (ModSharedState.Change change : List.of(
                ModSharedState.perThreadCopy("turbo"), ModSharedState.perThreadCopy("gone"),
                ModSharedState.fieldCalls("shouldSignal", "com/axalotl/fabrolia/common/utils/WireSignal",
                        "setGivePower", "getGivePower", "update"))) {
            change.apply(node, missing);
        }
        assertEquals(List.of("gone", "shouldSignal in update()"), missing);
        // The two classes have to agree on each other.
        Map<String, byte[]> classes = Map.of(Wire.class.getName(), bytes(node),
                Turbo.class.getName(), bytes(readClass(Turbo.class)));
        Class<?> changed = new ChildFirst(classes).loadClass(Wire.class.getName());
        Object wire = changed.getDeclaredConstructor().newInstance();

        assertEquals(1, invoke(changed, "update", wire));
        assertEquals(2, invoke(changed, "update", wire));
        assertEquals(true, invoke(changed, "getGivePower", wire));
        invoke(changed, "setGivePower", wire, false);
        assertEquals(false, invoke(changed, "getGivePower", wire));
        assertFalse(com.axalotl.fabrolia.common.utils.WireSignal.get(), "vanilla's reads see it, too");
        FutureTask<Object> other = new FutureTask<>(() ->
                List.of(invoke(changed, "update", wire), invoke(changed, "getGivePower", wire)));
        new Thread(other).start();
        assertEquals(List.of(1, true), other.get());
        invoke(changed, "setGivePower", wire, true);
        assertTrue(com.axalotl.fabrolia.common.utils.WireSignal.get());
        var field = changed.getDeclaredField("shouldSignal");
        field.setAccessible(true);
        assertEquals(true, field.get(wire), "the field itself is not used any more");

        Object shared = new Object();
        assertSame(shared, ThreadFields.copy(wire, shared), "a class without the constructor is shared as before");
        assertNull(ThreadFields.copy(wire, null));
    }

    public static class ServuxLevel {
        private boolean servux_preventBlockUpdates;

        public boolean servux_getShouldPreventBlockUpdates() {
            return this.servux_preventBlockUpdates;
        }

        public void servux_setShouldPreventBlockUpdates(boolean preventUpdates) {
            this.servux_preventBlockUpdates = preventUpdates;
        }
    }

    @Test
    void servuxUpdateSuppressionFlagStaysOnThePastingThread() throws Exception {
        ClassNode node = readClass(ServuxLevel.class);
        ModSharedState.apply("net.minecraft.world.level.Level", node, "servux"::equals);
        Class<?> changed = new ChildFirst(Map.of(ServuxLevel.class.getName(), bytes(node)))
                .loadClass(ServuxLevel.class.getName());
        Object level = changed.getDeclaredConstructor().newInstance();

        assertEquals(false, invoke(changed, "servux_getShouldPreventBlockUpdates", level));
        invoke(changed, "servux_setShouldPreventBlockUpdates", level, true);
        try {
            assertEquals(true, invoke(changed, "servux_getShouldPreventBlockUpdates", level),
                    "Main's own paste keeps its suppression");
            FutureTask<Object> island = new FutureTask<>(() ->
                    invoke(changed, "servux_getShouldPreventBlockUpdates", level));
            new Thread(island).start();
            assertEquals(false, island.get(), "another island must not see Main's Servux paste flag");
        } finally {
            invoke(changed, "servux_setShouldPreventBlockUpdates", level, false);
        }
        assertEquals(false, invoke(changed, "servux_getShouldPreventBlockUpdates", level));
    }

    static class Profile {
        static final it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap<String> TIMES =
                new it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap<>();

        static it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap<String> times() {
            return TIMES;
        }
    }

    @Test
    void sumsAreCountedFromSeveralThreads() throws Exception {
        List<String> missing = new ArrayList<>();
        Class<?> changed = change(Profile.class, missing, ModSharedState.shared("TIMES"));
        assertEquals(List.of(), missing);
        @SuppressWarnings("unchecked")
        var times = (it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap<String>) invoke(changed, "times", null);
        assertSame(times, SharedCollections.sharedCounts(times));
        assertNull(SharedCollections.sharedCounts(null));
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            Thread thread = new Thread(() -> {
                for (int round = 0; round < 5_000; round++) {
                    times.addTo("type" + round % 700, 2L);
                    times.addTo("all", 1L);
                    times.put("last", round);
                }
            });
            threads.add(thread);
            thread.start();
        }
        for (int i = 0; i < 50; i++) {
            long sum = 0L;
            for (var entry : times.object2LongEntrySet()) {
                sum += entry.getLongValue();
            }
            assertTrue(sum >= 0L);
        }
        for (Thread thread : threads) {
            thread.join();
        }
        assertEquals(20_000L, times.getLong("all"));
        assertEquals(702, times.object2LongEntrySet().size());
        assertTrue(times.containsKey("last"));
        assertEquals(20_000L, times.removeLong("all"));
        times.clear();
        assertTrue(times.isEmpty());
    }

    static class Locks {
        void run() {
        }

        static void run(int amount) {
        }

        void other() {
        }
    }

    @Test
    void aMonitorCoversEveryMethodOfThatName() throws Exception {
        ClassNode node = readClass(Locks.class);
        List<String> missing = new ArrayList<>();
        ModSharedState.monitor("run").apply(node, missing);
        assertEquals(List.of(), missing);
        for (MethodNode method : node.methods) {
            assertEquals(method.name.equals("run"), (method.access & Opcodes.ACC_SYNCHRONIZED) != 0,
                    method.name + method.desc);
        }
    }

    static class Ticks {
        int run(int ticks) {
            try {
                return 100 / ticks;
            } catch (ArithmeticException none) {
                return 0;
            }
        }
    }

    @Test
    void aRefusedMethodEndsWithTheErrorOfTheMod() throws Exception {
        List<String> missing = new ArrayList<>();
        Class<?> changed = change(Ticks.class, missing,
                ModSharedState.refused("run", "java/lang/UnsupportedOperationException", "not here"));
        assertEquals(List.of(), missing);
        var constructor = changed.getDeclaredConstructor();
        constructor.setAccessible(true);
        Object ticks = constructor.newInstance();
        var error = assertThrows(InvocationTargetException.class, () -> invoke(changed, "run", ticks, 5)).getCause();
        assertInstanceOf(UnsupportedOperationException.class, error);
        assertEquals("not here", error.getMessage());
    }

    @Test
    void whatAModNoLongerHasIsReported() throws Exception {
        ClassNode node = readClass(Calls.class);
        List<String> missing = new ArrayList<>();
        ModSharedState.monitor("gone").apply(node, missing);
        ModSharedState.shared("gone", "captured").apply(node, missing);
        ModSharedState.perThread("gone", "stack", "amounts").apply(node, missing);
        ModSharedState.perThreadFlag("gone/Flags", "busy").apply(node, missing);
        ModSharedState.perThreadCollection("gone", "captured").apply(node, missing);
        ModSharedState.perIslandMap("gone", "loot").apply(node, missing);
        assertEquals(List.of("gone()", "gone", "captured as a plain collection", "gone",
                "stack as an object field", "amounts as an object field", "use of busy",
                "gone as a plain static collection", "captured as a plain static collection",
                "gone as a static map", "loot as a static map"), missing);
    }

    // --- Alternate Current ---

    public interface Config {
        int[] LOADS = new int[1];

        static Config forLevel(Object level, Object storage) {
            return new Config() {
            };
        }

        default void load() {
            LOADS[0]++;
        }
    }

    public static class WireHandler implements ThreadWireHandlers.LevelHandler {
        final Object level;
        private final Config config;
        final ArrayDeque<String> search;
        final Map<Thread, Object> handlers = new ConcurrentHashMap<>();

        public WireHandler(Object level, Object storage) {
            this.level = level;
            this.config = Config.forLevel(level, storage);
            this.config.load();
            this.search = new ArrayDeque<>();
        }

        public Object state() {
            return new Object[]{level, config, search};
        }

        @Override
        public Map<Thread, Object> fabrolia$threadHandlers() {
            return handlers;
        }
    }

    public static class Level {
        WireHandler wireHandler;

        public WireHandler alternate_current$getWireHandler() {
            return this.wireHandler;
        }
    }

    @Test
    void everyThreadHasItsOwnWireHandlerWithTheSameConfiguration() throws Exception {
        // The stand-ins above, under the names the transform looks for.
        String here = getClass().getName().replace('.', '/') + "$";
        Map<String, String> names = Map.of(
                here + "WireHandler", "alternate/current/wire/WireHandler",
                here + "Config", "alternate/current/wire/Config",
                here + "Config$1", "alternate/current/wire/Config$1",
                here + "Level", "net/minecraft/server/level/ServerLevel");
        ClassNode handler = renamed(WireHandler.class, names);
        ClassNode level = renamed(Level.class, names);
        retype(handler);

        List<String> missing = new ArrayList<>();
        WireHandlerTransform.changeHandler(handler, missing);
        WireHandlerTransform.changeLevel(level, missing);
        assertEquals(List.of(), missing);

        Map<String, byte[]> classes = new HashMap<>();
        classes.put("alternate.current.wire.WireHandler", bytes(handler));
        classes.put("net.minecraft.server.level.ServerLevel", bytes(level));
        ClassNode config = renamed(Config.class, names);
        retype(config);
        classes.put("alternate.current.wire.Config", bytes(config));
        ClassNode configImpl = renamed(Class.forName(getClass().getName() + "$Config$1"), names);
        classes.put(configImpl.name.replace('/', '.'), bytes(configImpl));
        classes.put("net.minecraft.world.level.storage.LevelStorageSource$LevelStorageAccess", emptyClass(
                "net/minecraft/world/level/storage/LevelStorageSource$LevelStorageAccess"));
        ClassLoader loader = new ChildFirst(classes);

        Class<?> levelClass = loader.loadClass("net.minecraft.server.level.ServerLevel");
        Class<?> handlerClass = loader.loadClass("alternate.current.wire.WireHandler");
        var levelConstructor = levelClass.getDeclaredConstructor();
        levelConstructor.setAccessible(true);
        Object world = levelConstructor.newInstance();
        assertNull(invoke(levelClass, "alternate_current$getWireHandler", world));
        var constructor = handlerClass.getDeclaredConstructor(levelClass, loader.loadClass(
                "net.minecraft.world.level.storage.LevelStorageSource$LevelStorageAccess"));
        constructor.setAccessible(true);
        Object shared = constructor.newInstance(world, null);
        var field = levelClass.getDeclaredField("wireHandler");
        field.setAccessible(true);
        field.set(world, shared);
        var counter = loader.loadClass("alternate.current.wire.Config").getDeclaredField("LOADS");
        counter.setAccessible(true);
        int[] loads = (int[]) counter.get(null);
        assertEquals(1, loads[0]);

        Object mine = invoke(levelClass, "alternate_current$getWireHandler", world);
        assertSame(mine, invoke(levelClass, "alternate_current$getWireHandler", world));
        FutureTask<Object> other = new FutureTask<>(() ->
                invoke(levelClass, "alternate_current$getWireHandler", world));
        new Thread(other).start();
        Object theirs = other.get();
        assertNotSame(mine, theirs);

        Object[] a = (Object[]) invoke(handlerClass, "state", mine);
        Object[] b = (Object[]) invoke(handlerClass, "state", theirs);
        Object[] original = (Object[]) invoke(handlerClass, "state", shared);
        assertSame(world, a[0]);
        assertSame(world, b[0]);
        assertSame(original[1], a[1], "the command changes the configuration of all of them");
        assertSame(original[1], b[1]);
        assertNotSame(a[2], b[2]);
        assertEquals(1, loads[0], "the configuration file is read once");
    }

    /** Gives {@code Object} parameters and fields the types the mod declares. */
    private static void retype(ClassNode node) {
        String level = "Lnet/minecraft/server/level/ServerLevel;";
        String storage = "Lnet/minecraft/world/level/storage/LevelStorageSource$LevelStorageAccess;";
        String two = "(Ljava/lang/Object;Ljava/lang/Object;)";
        node.fields.stream().filter(field -> field.name.equals("level")).forEach(field -> field.desc = level);
        for (MethodNode method : node.methods) {
            method.desc = method.desc.replace(two, "(" + level + storage + ")");
            method.instructions.forEach(instruction -> {
                if (instruction instanceof org.objectweb.asm.tree.MethodInsnNode call) {
                    call.desc = call.desc.replace(two, "(" + level + storage + ")");
                } else if (instruction instanceof org.objectweb.asm.tree.FieldInsnNode access
                        && access.name.equals("level")) {
                    access.desc = level;
                }
            });
        }
    }

    // --- helpers ---

    private static Class<?> change(Class<?> type, List<String> missing, ModSharedState.Change... changes)
            throws Exception {
        ClassNode node = readClass(type);
        for (ModSharedState.Change change : changes) {
            change.apply(node, missing);
        }
        return new ChildFirst(Map.of(type.getName(), bytes(node))).loadClass(type.getName());
    }

    /** Written as is: the changes must keep maxima and stack maps right on their own. */
    private static byte[] bytes(ClassNode node) {
        ClassWriter writer = new ClassWriter(0);
        node.accept(writer);
        return writer.toByteArray();
    }

    private static byte[] emptyClass(String name) {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);
        return writer.toByteArray();
    }

    private static ClassNode renamed(Class<?> type, Map<String, String> names) throws IOException {
        ClassNode node = new ClassNode();
        readClass(type).accept(new ClassRemapper(node, new SimpleRemapper(Opcodes.ASM9, names)));
        node.nestHostClass = null;
        node.nestMembers = null;
        node.innerClasses.clear();
        node.outerClass = null;
        return node;
    }

    private static Object invoke(Class<?> type, String name, Object target, Object... arguments) throws Exception {
        for (var method : type.getDeclaredMethods()) {
            if (method.getName().equals(name) && method.getParameterCount() == arguments.length) {
                method.setAccessible(true);
                return method.invoke(target, arguments);
            }
        }
        throw new NoSuchMethodException(name);
    }

    private static final class ChildFirst extends ClassLoader {
        private final Map<String, byte[]> classes;

        ChildFirst(Map<String, byte[]> classes) {
            super(ModSharedStateTest.class.getClassLoader());
            this.classes = classes;
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            byte[] bytes = classes.get(name);
            if (bytes == null) {
                return super.loadClass(name, resolve);
            }
            Class<?> loaded = findLoadedClass(name);
            return loaded != null ? loaded : defineClass(name, bytes, 0, bytes.length);
        }
    }
}
