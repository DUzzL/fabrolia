package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class MainTrackerSkipTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void aMovementBeforeTheVanillaVisitLeavesTheTrackerInTheLivePass() throws Exception {
        Fixture f = new Fixture();
        assertTrue(f.proof.allows(f.owner, IslandTrackedEntityAccess.TRACKING_ACTIVE, f.generation));
        // The entity mutation hook invalidates before moving the entity or changing its rider tree.
        MainTrackerSkip.invalidate(f.proof);
        assertFalse(f.proof.allows(f.owner, IslandTrackedEntityAccess.TRACKING_ACTIVE, f.generation));
    }

    @Test
    void aCompletedSimulationWaveInvalidatesTheOldRangeProof() throws Exception {
        Fixture f = new Fixture();
        assertTrue(f.proof.allows(f.owner, IslandTrackedEntityAccess.TRACKING_ACTIVE, f.generation));
        f.view.levels = CompletedChunkLevels.empty((byte) 44);
        assertFalse(f.proof.allows(f.owner, IslandTrackedEntityAccess.TRACKING_ACTIVE, f.generation));
    }

    @Test
    void carryingOrRetiringTheOwnerCannotReuseThePredecessorProof() throws Exception {
        Fixture f = new Fixture();
        int active = IslandTrackedEntityAccess.TRACKING_ACTIVE;
        assertTrue(f.proof.allows(f.owner, active, f.generation));
        assertFalse(f.proof.allows(null, active, f.generation));
        assertFalse(f.proof.allows(new IslandRegistry.PIsland(2, 0), active, f.generation));
        assertFalse(f.proof.allows(f.owner, IslandTrackedEntityAccess.TRACKING_RETIRED, f.generation));
        assertFalse(f.proof.allows(f.owner, active, f.generation + 1));
        f.owner.retired = true;
        assertFalse(f.proof.allows(f.owner, active, f.generation));
    }

    private static final class Fixture {
        final IslandRegistry.PIsland owner = new IslandRegistry.PIsland(1, 0);
        final MainTrackerSkip.Proof proof = new MainTrackerSkip.Proof();
        final View view = new View();
        final long generation = 1;

        Fixture() throws Exception {
            ServerLevel level = TestUnsafe.allocate(TickDomainsProductionPathTest.TestLevel.class);
            MinecraftServer server = TestUnsafe.allocate(TestDedicatedServer.class);
            TestUnsafe.setField(server, MinecraftServer.class, "serverThread", Thread.currentThread());
            var runtime = new RegionizedServer(level, new RegionGrid(2));
            runtime.asyncActive = true;
            proof.basis = new MainTrackerSkip.Basis(owner, runtime, server, generation, view, view.levels);
        }
    }

    private static final class View implements CompletedSimulationView {
        volatile CompletedChunkLevels levels = CompletedChunkLevels.empty((byte) 31);
        @Override public int fabrolia$completedLevel(long key) { return levels.get(key); }
        @Override public CompletedChunkLevels fabrolia$completedLevels() { return levels; }
    }
}
