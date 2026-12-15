package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;
import com.axalotl.fabrolia.common.testsupport.TestSources;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** Audit D-13: a crystal destroyed outside the central End island reaches the fight on Main. */
final class DragonCrystalRoutingTest {

    @Test
    void withoutARuntimeTheVanillaBodyRunsInline() {
        AtomicBoolean ran = new AtomicBoolean();
        DragonCrystalRouting.onCrystalDestroyed(null, null, () -> ran.set(true));
        assertTrue(ran.get());
    }

    @Test
    void fightHookRoutesThroughTheCentralOwner() throws Exception {
        String mixin = TestSources.fabroliaSource("common/mixin/world/DragonFightTickMixin.java");
        assertTrue(mixin.contains("@WrapMethod(method = \"onCrystalDestroyed\")")
                && mixin.contains("DragonCrystalRouting.onCrystalDestroyed(")
                && mixin.contains("() -> original.call(crystal, source)"));
        String routing = TestSources.fabroliaSource("common/regions/DragonCrystalRouting.java");
        int central = routing.indexOf("rs.islandOwnerOfChunk(ChunkPos.pack(0, 0))");
        int worker = routing.indexOf("Thread.currentThread() instanceof RegionWorkerThread", central);
        int own = routing.indexOf("rs.islandOwnerOfChunk(crystal.chunkPosition().pack()) == central", worker);
        int main = routing.indexOf("IslandCommands.mainHolds(central)", own);
        int later = routing.indexOf("RegionScheduler.enqueueMainOnlyLater(", main);
        int fence = routing.indexOf("AsyncIslandPlayerTicks.runFencedMainMutation(", later);
        assertTrue(central >= 0 && worker > central && own > worker && main > own && later > main && fence > later,
                "inline only on the central owner, otherwise later on Main under the fence");
    }
}
