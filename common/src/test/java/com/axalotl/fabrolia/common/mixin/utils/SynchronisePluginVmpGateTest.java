package com.axalotl.fabrolia.common.mixin.utils;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Without VMP the common config's plugin rejects every Fabrolia VMP mixin before Mixin
 * resolves its declared target, so a server without VMP logs no "Error loading class"
 * for VMP's {@code @Pseudo} targets. The unit-test JVM has no loader mod list, so VMP
 * counts as absent here.
 */
class SynchronisePluginVmpGateTest {
    @Test
    void vmpMixinsAreRejectedWithoutVmp() throws Exception {
        assertFalse(MixinCanceller.modLoaded("vmp"));
        var plugin = new SynchronisePlugin();
        String prefix = "com.axalotl.fabrolia.common.mixin.";
        Path root = Path.of("src/main");
        if (!Files.isDirectory(root)) root = Path.of("common").resolve(root);
        String config = Files.readString(root.resolve("resources/fabrolia.common.mixins.json"));
        int seen = 0;
        try (var files = Files.list(root.resolve("java/com/axalotl/fabrolia/common/mixin/vmp"))) {
            for (Path file : files.toList()) {
                String name = file.getFileName().toString().replace(".java", "");
                assertTrue(config.contains("\"vmp." + name + "\""), name);
                assertFalse(plugin.shouldApplyMixin("com.ishland.vmp.common.maps.AreaMap", prefix + "vmp." + name), name);
                assertFalse(plugin.shouldApplyMixin("net.minecraft.server.level.ChunkMap", prefix + "vmp." + name), name);
                seen++;
            }
        }
        assertEquals(4, seen);
        assertTrue(plugin.shouldApplyMixin("net.minecraft.server.level.ChunkMap", prefix + "server.ChunkMapMixin"));
        assertTrue(plugin.shouldApplyMixin("net.minecraft.server.level.ChunkMap", prefix + "lithium.LithiumServerLevel"));
    }
}
