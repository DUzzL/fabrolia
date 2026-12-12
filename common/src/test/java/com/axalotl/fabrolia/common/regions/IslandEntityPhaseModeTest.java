package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** Loader persistence coverage; the loader modules are outside common's test classpath. */
class IslandEntityPhaseModeTest {

    @Test
    void fabricAndNeoForgePersistTheMode() throws Exception {
        String fabric = source("fabric/src/main/java/com/axalotl/fabrolia/fabric/config/FabroliaConfig.java");
        assertTrue(fabric.contains("bool(\"islandEntityParallel\""));
        assertTrue(fabric.contains("() -> islandEntityParallel, v -> islandEntityParallel = v"));

        String neoForge = source("neoforge/src/main/java/com/axalotl/fabrolia/neoforge/config/FabroliaConfig.java");
        assertTrue(neoForge.contains("ModConfigSpec.BooleanValue islandEntityParallel"));
        assertTrue(neoForge.contains("define(\"islandEntityParallel\""));
        assertTrue(neoForge.contains("FabroliaConfig.islandEntityParallel = islandEntityParallel.get()"));
        assertTrue(neoForge.contains("islandEntityParallel.set(com.axalotl.fabrolia.common.config.FabroliaConfig.islandEntityParallel)"));
    }

    private static String source(String relative) throws Exception {
        Path root = Paths.get("").toAbsolutePath();
        for (int i = 0; i < 6 && root != null; i++, root = root.getParent()) {
            Path file = root.resolve(relative);
            if (Files.isRegularFile(file)) return Files.readString(file);
        }
        Assumptions.assumeTrue(false, relative + " not found");
        return "";
    }
}
