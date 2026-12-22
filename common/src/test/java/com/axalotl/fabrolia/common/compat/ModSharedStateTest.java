package com.axalotl.fabrolia.common.compat;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.SimpleRemapper;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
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
            List.of("net.minecraft.server.network.ServerGamePacketListenerImpl", "polymer-core"));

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
        static ArrayDeque<String> stack = new ArrayDeque<>();
        static WeakHashMap<Object, String> loot = new WeakHashMap<>();

        boolean begin(String name) {
            if (Flags.busy) {
                return false;
            }
            Flags.busy = true;
            captured = new int[1];
            stack.push(name);
            loot.put(this, name);
            return true;
        }

        void add(int amount) {
            if (captured != null) {
                captured[0] += amount;
            }
        }

        String end() {
            int[] result = captured;
            captured = null;
            Flags.busy = false;
            return stack.pop() + loot.remove(this) + result[0];
        }
    }

    @Test
    void aCallSeesOnlyItsOwnThreadsState() throws Exception {
        String flags = Flags.class.getName().replace('.', '/');
        List<String> missing = new ArrayList<>();
        Class<?> changed = change(Calls.class, missing,
                ModSharedState.perThread("captured"),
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
        assertEquals("workerworker5", other.get());
        invoke(changed, "add", calls, 4);
        assertEquals("mainmain7", invoke(changed, "end", calls));
        invoke(changed, "add", calls, 1);
        assertFalse(Flags.busy, "the mod's own field is not used any more");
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

    @Test
    void whatAModNoLongerHasIsReported() throws Exception {
        ClassNode node = readClass(Calls.class);
        List<String> missing = new ArrayList<>();
        ModSharedState.monitor("gone").apply(node, missing);
        ModSharedState.shared("gone", "captured").apply(node, missing);
        ModSharedState.perThread("gone", "stack").apply(node, missing);
        ModSharedState.perThreadFlag("gone/Flags", "busy").apply(node, missing);
        ModSharedState.perThreadCollection("gone", "captured").apply(node, missing);
        assertEquals(List.of("gone()", "gone", "captured as a plain collection", "gone",
                "stack as an object field", "use of busy",
                "gone as a plain static collection", "captured as a plain static collection"), missing);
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
