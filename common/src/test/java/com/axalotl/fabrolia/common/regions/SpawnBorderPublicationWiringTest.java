package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import static com.axalotl.fabrolia.common.testsupport.TestSources.commonSource;
import static com.axalotl.fabrolia.common.testsupport.TestSources.section;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The islands' spawn gates read the level border that Main publishes. An island can reach its chunk pass
 * before Main's first chunk phase (a player online from the first level tick), so the border must be there
 * before the level turns async.
 */
class SpawnBorderPublicationWiringTest {

    @Test
    void mainPublishesTheBorderBeforeTheFirstUnitCanRun() throws Exception {
        String head = section(commonSource("regions/RegionizedServer.java"),
                "public void onLevelTickStart() {", "\n    }\n");
        int publish = head.indexOf("chunkPass.fabrolia$publishWorldBorder();");
        assertTrue(publish >= 0 && publish < head.indexOf("asyncActive = true;"),
                "the border is published before the level turns async");

        String cache = commonSource("mixin/server/ServerChunkCacheMixin.java");
        String census = section(cache, "fabrolia$laneCensusPassthrough(", "\n    }\n");
        assertTrue(census.contains("fabrolia$publishWorldBorder();"),
                "Main's chunk phase refreshes the border every tick");
    }
}
