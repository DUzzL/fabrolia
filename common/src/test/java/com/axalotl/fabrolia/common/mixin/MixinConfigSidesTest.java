package com.axalotl.fabrolia.common.mixin;

import com.axalotl.fabrolia.common.testsupport.TestSources;
import com.google.gson.JsonParser;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Mixin applies the "server" list on a dedicated server only. A singleplayer or LAN world runs the
 * same server code in the client's process, so every server mixin belongs in the common list.
 */
class MixinConfigSidesTest {

    @ParameterizedTest
    @ValueSource(strings = {
            "common/src/main/resources/fabrolia.common.mixins.json",
            "common/src/main/resources/fabrolia.fastutil.mixins.json",
            "fabric/src/main/resources/fabrolia.fabric.mixins.json",
            "neoforge/src/main/resources/fabrolia.neoforge.mixins.json"})
    void everyMixinAlsoAppliesToTheIntegratedServer(String config) throws Exception {
        var json = JsonParser.parseString(TestSources.repoSource(config)).getAsJsonObject();
        assertTrue(json.getAsJsonArray("server").isEmpty(), config + " has mixins for a dedicated server only");
        assertTrue(json.getAsJsonArray("client").isEmpty(), config + " has mixins for a client only");
    }
}
