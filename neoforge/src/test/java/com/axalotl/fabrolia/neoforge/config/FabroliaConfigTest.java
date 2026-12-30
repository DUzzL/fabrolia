package com.axalotl.fabrolia.neoforge.config;

import com.electronwill.nightconfig.core.CommentedConfig;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class FabroliaConfigTest {
    @Test void freshConfigDefaultsToCachePlacementAndKeepsAnExplicitOptOut() {
        var config = CommentedConfig.inMemory();
        String key = "regions.regionWorkerCores";
        FabroliaConfig.SPEC.correct(config);
        assertEquals("cache", config.get(key));

        config.set(key, "off");
        FabroliaConfig.SPEC.correct(config);
        assertEquals("off", config.get(key));
    }
}
