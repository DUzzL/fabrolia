package com.axalotl.fabrolia.common.compat;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.io.IOException;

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

    private static JsonObject json(String path) throws IOException {
        return JsonParser.parseString(repoSource(path)).getAsJsonObject();
    }
}
