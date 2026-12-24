package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import com.axalotl.fabrolia.common.testsupport.TestSources;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Audit D-17: NeoForge starts, creates level runtimes and stops like Fabric. */
final class NeoForgeLifecycleParityTest {

    @Test
    void neoForgeLifecycleMatchesFabric() throws Exception {
        String mod = TestSources.repoSource("neoforge/src/main/java/com/axalotl/fabrolia/neoforge/FabroliaNeoForge.java");
        int start = mod.indexOf("public void onServerAboutToStart(ServerAboutToStartEvent event)");
        int load = mod.indexOf("loadConfig();", start);
        int scheduler = mod.indexOf("RegionScheduler.start(event.getServer());", load);
        assertTrue(start >= 0 && load > start && scheduler > load, "config and scheduler before loadLevel");
        assertFalse(mod.contains("(ServerStartingEvent event)"), "nothing waits for the post-load start event");
        assertTrue(mod.contains("public void onLevelLoad(LevelEvent.Load event)")
                && mod.contains("RegionScheduler.forLevel(sl);"), "each level runtime exists before its chunks load");
        assertFalse(mod.contains("(ServerStoppingEvent event)"), "the runtime stops at stopServer head instead");

        String stop = TestSources.repoSource("neoforge/src/main/java/com/axalotl/fabrolia/neoforge/mixin/server/ServerStopRuntimeMixin.java");
        assertTrue(stop.contains("@Inject(method = \"stopServer\", at = @At(\"HEAD\"))")
                && stop.contains("ParallelProcessor.stopServerRuntime();"));
        assertTrue(stop.indexOf("ServerLifecycleHooks;handleServerStopping(") < stop.indexOf("method = \"stopServer\""),
                "the islands end before the mods hear of the stop");
        String fabric = TestSources.repoSource("fabric/src/main/java/com/axalotl/fabrolia/fabric/mixin/server/ServerStopRuntimeMixin.java");
        assertTrue(fabric.contains("@Mixin(value = MinecraftServer.class, priority = 500)")
                && fabric.contains("@Inject(method = \"stopServer\", at = @At(\"HEAD\"))")
                && fabric.contains("ParallelProcessor.stopServerRuntime();"),
                "and on Fabric as well: ahead of Fabric API's mixin of the default priority, which calls the event");
        assertTrue(TestSources.repoSource("fabric/src/main/resources/fabrolia.fabric.mixins.json")
                .contains("\"server.ServerStopRuntimeMixin\""));
        assertTrue(TestSources.repoSource("neoforge/src/main/resources/fabrolia.neoforge.mixins.json")
                .contains("\"server.ServerStopRuntimeMixin\""));

        String config = TestSources.repoSource("neoforge/src/main/java/com/axalotl/fabrolia/neoforge/config/FabroliaConfig.java");
        assertTrue(config.contains("FabroliaConfig.synchronizedEntities = entities;")
                && !config.contains("crossDimLinkedPairs"), "empty lists stay empty");

        String toml = TestSources.repoSource("neoforge/src/main/resources/META-INF/neoforge.mods.toml");
        int c2me = toml.indexOf("modId = \"c2me\"");
        assertTrue(c2me > 0 && toml.indexOf("versionRange = \"(,0.4.2-alpha.0.88)\"", c2me) > c2me,
                "same C2ME floor as Fabric's breaks");
    }
}
