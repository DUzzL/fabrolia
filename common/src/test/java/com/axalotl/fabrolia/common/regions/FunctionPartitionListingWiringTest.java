package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A function pass claims the entities its partition's regions list; the owner-local guards ask
 * {@code owns}, which reads the entity's own level and region key. A listing that is no longer
 * membership (a player listed in a region of the level it just left through a portal) must not
 * become a pass member: the guard then stops the server for a body that did nothing wrong.
 * Pins that every candidate source applies the membership rule {@code owns} applies.
 */
class FunctionPartitionListingWiringTest {

    @Test
    void everyCandidateSourceTakesOnlyListingsThatAreMembership() throws Exception {
        String partition = Files.readString(Path.of(
                "src/main/java/com/axalotl/fabrolia/common/regions/FunctionPartition.java"));
        assertTrue(partition.contains("if (live(e) && listedHere(e, level, null)) out.add(e);"),
                "the Main remainder of a non-async level: the level's own entities only");
        assertTrue(partition.contains("if (live(e) && listedHere(e, level, r)) out.add(e);"),
                "the Main remainder of an async level: listed where the entity's key says");
        assertTrue(partition.contains("if (live(e) && listedHere(e, level, r) && tickOwnedByCurrentThread(e)) out.add(e);"),
                "an island's regions: listed where the entity's key says");
        // The fourth source is the Main-sync tree partition: the members of the tree whose body Main runs.
        assertEquals(4, count(partition, "if (live(e)"), "three region or tick-list sources and the tree");
        assertEquals(3, count(partition, "listedHere(e, level, "), "each region or tick-list source applies the rule");
        String rule = partition.substring(partition.indexOf("private static boolean listedHere("),
                partition.indexOf("private static boolean live("));
        assertTrue(rule.contains("if (e.level() == level")
                        && rule.contains("((RegionKeyed) e).fabrolia$getRegionKey() == listed.gridKey"),
                "membership is the entity's own level and region key, as owns reads them");
        assertTrue(rule.contains("FOREIGN_LISTINGS.increment();") && rule.contains("ThrottledLog.warn("),
                "a listing that is not membership is counted and reported, not passed");
    }

    @Test
    void aLineSelectsOnlyMembersThePartitionStillOwns() throws Exception {
        String partition = Files.readString(Path.of(
                "src/main/java/com/axalotl/fabrolia/common/regions/FunctionPartition.java"));
        String select = partition.substring(partition.indexOf("public List<Entity> select(EntitySelector selector"),
                partition.indexOf("public final Pass open("));
        assertEquals(2, count(select, "if (!stillOwned("), "players and entities alike");
        assertTrue(select.indexOf("if (!stillOwned(player)) continue;") < select.indexOf("if (predicate.test(player)) out.add(player);")
                        && select.indexOf("if (!stillOwned(e)) continue;") < select.indexOf("if (predicate.test(e)) out.add(e);"),
                "the ownership check comes before the selector's own predicate");
        String still = partition.substring(partition.indexOf("private boolean stillOwned(Entity e) {"));
        assertTrue(still.startsWith("private boolean stillOwned(Entity e) {\n            if (partition.owns(e)) return true;"),
                "the check is the guard's own rule");
    }

    private static int count(String text, String needle) {
        int n = 0;
        for (int i = text.indexOf(needle); i >= 0; i = text.indexOf(needle, i + 1)) n++;
        return n;
    }
}
