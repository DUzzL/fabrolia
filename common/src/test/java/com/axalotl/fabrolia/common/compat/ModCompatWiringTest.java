package com.axalotl.fabrolia.common.compat;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.zip.ZipFile;

import static com.axalotl.fabrolia.common.testsupport.TestAsm.assertField;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.callCount;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.readJarClass;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.uniqueMethod;
import static com.axalotl.fabrolia.common.testsupport.TestSources.fabroliaSource;
import static com.axalotl.fabrolia.common.testsupport.TestSources.repoSource;
import static com.axalotl.fabrolia.common.testsupport.TestSources.section;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** How the pieces that keep other mods working are connected in the loader modules. */
class ModCompatWiringTest {

    @Test
    void theFastutilLocksComeFromAConfigThatMayFail() throws IOException {
        JsonObject optional = json("common/src/main/resources/fabrolia.fastutil.mixins.json");
        assertFalse(optional.get("required").getAsBoolean(),
                "a mod that loads one of the classes early must not stop the start");
        assertEquals("[\"FastUtilSynchronizeMixin\"]", optional.getAsJsonArray("mixins").toString());
        JsonObject common = json("common/src/main/resources/fabrolia.common.mixins.json");
        assertEquals(common.get("plugin"), optional.get("plugin"), "the plugin adds the monitors");
        assertFalse(common.getAsJsonArray("mixins").toString().contains("FastUtilSynchronizeMixin"));

        assertTrue(json("fabric/src/main/resources/fabric.mod.json").getAsJsonArray("mixins").toString()
                .contains("\"fabrolia.fastutil.mixins.json\""));
        assertTrue(repoSource("neoforge/src/main/resources/META-INF/neoforge.mods.toml")
                .contains("config = \"fabrolia.fastutil.mixins.json\""));
    }

    @Test
    void theNeoForgeMetadataNamesVersionsOfEveryIncompatibleMod() throws IOException {
        String[] entries = repoSource("neoforge/src/main/resources/META-INF/neoforge.mods.toml")
                .split("\\[\\[dependencies\\.fabrolia]]");
        int incompatible = 0;
        for (String entry : entries) {
            if (!entry.contains("type = \"incompatible\"")) continue;
            incompatible++;
            assertFalse(entry.contains("versionRange = \"\""),
                    "an empty range contains no version, so the loader would accept the mod:" + entry);
        }
        assertEquals(3, incompatible);
    }

    @Test
    void balmsListIsReplacedOnlyWithBalmAndAfterItsOwnMixin() throws IOException {
        String gate = section(repoSource("fabric/src/main/java/com/axalotl/fabrolia/fabric/spawn/PerPlayerPlugin.java"),
                "boolean shouldApplyMixin(", "\n    }");
        assertTrue(gate.contains("\"com.axalotl.fabrolia.fabric.mixin.balm.\"")
                && gate.contains("isModLoaded(\"balm\")"));
        assertTrue(json("fabric/src/main/resources/fabrolia.fabric.mixins.json").getAsJsonArray("mixins")
                .toString().contains("\"balm.BalmLevelMixin\""));
        String mixin = repoSource("fabric/src/main/java/com/axalotl/fabrolia/fabric/mixin/balm/BalmLevelMixin.java");
        assertTrue(mixin.contains("@Mixin(value = Level.class, priority = 1500)"),
                "Balm merges the target method with priority 1000");
        assertTrue(mixin.contains("require = 0"), "another Balm version is a warning, not a failed start");
        assertTrue(repoSource("fabric/src/main/java/com/axalotl/fabrolia/fabric/FabroliaFabric.java")
                .contains("BalmFreshBlockEntities.installIfLoaded();"));
        assertTrue(repoSource("neoforge/src/main/java/com/axalotl/fabrolia/neoforge/FabroliaNeoForge.java")
                .contains("FreshBlockEntities.install(new NeoForgeFreshBlockEntities());"));
    }

    @Test
    void aSchedulerStopLeavesNoBlockEntityUnloaded() throws IOException {
        String finish = section(fabroliaSource("common/regions/RegionScheduler.java"),
                "private static Throwable finishQuiescedRuntime(", "\n    }");
        assertTrue(finish.contains("FreshBlockEntities.returnToLoader(rs)"));
        String drain = section(fabroliaSource("common/regions/FreshBlockEntities.java"),
                "public static void drainMain(Level level) {", "\n    }");
        int own = drain.indexOf("offer(serverLevel, loader.takeOwnList(serverLevel));");
        assertTrue(own >= 0 && own < drain.indexOf("drain("),
                "what the loader collected before the start is loaded first");
    }

    @Test
    void neoForgeSharedMapsAreLockedAndListenersRunOutside() throws IOException {
        String mixins = json("neoforge/src/main/resources/fabrolia.neoforge.mixins.json")
                .getAsJsonArray("mixins").toString();
        assertTrue(mixins.contains("\"world.CapabilityListenerHolderMixin\""));
        assertTrue(mixins.contains("\"world.ForcedChunkManagerMixin\""));
        String source = repoSource("neoforge/src/main/java/com/axalotl/fabrolia/neoforge/mixin/world/"
                + "CapabilityListenerHolderMixin.java");
        String body = section(source, "private void fabrolia$invalidate(", "\n    }\n");
        int depth = 0;
        int lock = -1;
        int call = body.indexOf("listener.onInvalidate()");
        assertTrue(call > 0);
        for (int i = 0; i < call; i++) {
            if (body.startsWith("synchronized (", i)) lock = depth;
            char c = body.charAt(i);
            if (c == '{') depth++;
            if (c == '}' && --depth == lock) lock = -1;
        }
        assertEquals(-1, lock, "a listener is mod code: it may wait for Main, which takes this lock");
    }

    @Test
    void aModClassIsLookedUpTheWayBothLoadersSupport() throws IOException {
        String lookup = section(fabroliaSource("common/mixin/utils/SynchronisePlugin.java"),
                "private static boolean classExists(", "\n    }");
        assertTrue(lookup.contains("getClassNode(className, true)"),
                "NeoForge's loader throws when asked for untransformed bytes, and the server does not start");
    }

    @Test
    void aTicketAndItsLoadGoToMainTogether() throws IOException {
        String source = fabroliaSource("common/mixin/server/WorkerTicketRouteMixin.java");
        String route = section(source, "fabrolia$routeWorkerTicketLoadToMain(", "\n    }\n");
        assertTrue(route.contains("RegionScheduler.enqueueGlobalMainOnly("));
        assertTrue(route.contains("self.addTicketAndLoadWithRadius(type, pos, radius).whenComplete("),
                "Main runs vanilla's whole method, not only the ticket");
        assertTrue(route.contains("loaded.completeExceptionally(failure)"));
        assertFalse(route.contains(".join()"), "a worker never waits for Main here");
    }

    /** A chunk loader that adds its ticket and removes it in the same tick must not leave it behind. */
    @Test
    void theRemovalOfATicketStaysBehindTheTicket() throws IOException {
        String source = fabroliaSource("common/mixin/server/WorkerTicketRouteMixin.java");
        for (String method : new String[]{"addTicketWithRadius", "removeTicketWithRadius"}) {
            String route = section(source, "@WrapMethod(method = \"" + method + "\")", "\n    }\n");
            assertTrue(route.contains("original.call(type, pos, radius);"), method);
            assertTrue(route.contains("RegionScheduler.enqueueGlobalMainOnly(this.fabrolia$onTheWay.")
                    && route.contains("() -> self." + method + "(type, pos, radius)));"), method);
            int settle = route.indexOf("this.fabrolia$onTheWay.settle(ticket);");
            assertTrue(settle > 0 && route.indexOf("original.call(") > settle,
                    "the changes that islands left come before Main's own: " + method);
        }
        assertTrue(section(source, "@WrapMethod(method = \"addTicketAndLoadWithRadius\")", "\n    }\n")
                .contains("enqueueGlobalMainOnly(this.fabrolia$onTheWay.handOver("),
                "a removal behind it must not run first: vanilla then finds no chunk to load, and the server stops");
    }

    /** A warp plate sent an item to another island, and that island ran the plate again. */
    @Test
    void anItemDoesNotRepeatAMovementOnAnotherIsland() throws IOException {
        String mixins = json("common/src/main/resources/fabrolia.common.mixins.json").getAsJsonArray("mixins").toString();
        assertTrue(mixins.contains("\"entity.EntityLastMovementsMixin\"")
                && mixins.contains("\"entity.EntityMovementAccessor\""));
        String source = fabroliaSource("common/mixin/entity/EntityLastMovementsMixin.java");
        assertTrue(source.contains("@Inject(method = \"applyEffectsFromBlocksForLastMovements()V\", at = @At(\"HEAD\"), require = 1)"));
        String body = section(source, "private void fabrolia$forgetMovementOnAnotherIsland(", "\n    }\n");
        int foreign = body.indexOf("if (rs.islandOwnerOfChunk(start) != owner || rs.islandOwnerOfChunk(end) != owner) {");
        assertTrue(foreign > 0 && body.indexOf("finalMovementsThisTick.clear();") > foreign,
                "on its own island an item repeats the movement as in vanilla");
    }

    @Test
    void tomsConnectorsLinkTheirIslandsBeforeTheyUseEachOther() throws IOException {
        String mixins = json("common/src/main/resources/fabrolia.common.mixins.json").getAsJsonArray("mixins").toString();
        assertTrue(mixins.contains("\"compat.toms.TomsRemoteChannelMixin\"")
                && mixins.contains("\"compat.toms.TomsWorldPosAccessor\""));
        assertTrue(section(fabroliaSource("common/mixin/utils/SynchronisePlugin.java"),
                "if (mixinClassName.startsWith(TOMS_MIXIN_PREFIX)) {", "\n        }")
                .contains("MixinCanceller.modLoaded(\"toms_storage\") && classExists(targetClassName)"));
        String source = fabroliaSource("common/mixin/compat/toms/TomsRemoteChannelMixin.java");
        assertTrue(source.contains("require = 0"), "another version of the mod must not stop the start");
        int ask = source.indexOf("!RemoteLinks.use(level, connector, otherLevel, place.fabrolia$pos())");
        int missing = source.indexOf("return null;", ask);
        assertTrue(ask > 0 && missing > ask && source.indexOf("return original.call(other, level);", missing) > missing);
    }

    /** The names the two mixins use. Run with {@code -Pfabrolia.modJars=<directory>[:<directory>]}. */
    @Test
    void tomsStorageStillLooksUpItsConnectorsThisWay() throws IOException {
        String directories = System.getProperty("fabrolia.modJars");
        Assumptions.assumeTrue(directories != null, "the mod jars are optional");
        int checked = 0;
        for (String directory : directories.split(File.pathSeparator)) {
            for (File jar : new File(directory).listFiles((dir, name) -> name.startsWith("toms_storage"))) {
                try (ZipFile zip = new ZipFile(jar)) {
                    ClassNode channel = readJarClass(zip, "com/tom/storagemod/inventory/RemoteConnections$Channel");
                    MethodNode lookup = uniqueMethod(channel, "findOthers");
                    assertEquals(1, callCount(lookup, "com/tom/storagemod/components/WorldPos", "getBlockEntity",
                            "(Lnet/minecraft/server/level/ServerLevel;)"
                                    + "Lnet/minecraft/world/level/block/entity/BlockEntity;"), jar.getName());
                    assertEquals(1, Arrays.stream(Type.getArgumentTypes(lookup.desc))
                            .filter(type -> type.getInternalName().equals("net/minecraft/core/BlockPos")).count());
                    ClassNode place = readJarClass(zip, "com/tom/storagemod/components/WorldPos");
                    assertField(place, "dim", "Lnet/minecraft/resources/ResourceKey;");
                    assertField(place, "pos", "Lnet/minecraft/core/BlockPos;");
                }
                checked++;
            }
        }
        assertTrue(checked > 0, "no jar of the mod in " + directories);
    }

    private static JsonObject json(String path) throws IOException {
        return JsonParser.parseString(repoSource(path)).getAsJsonObject();
    }
}
