package com.axalotl.fabrolia.common.regions;

import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.unsafe;

/** An ordinary (non-global-sprint) unit must not take the island claim while
 *  Main has announced interest through any interest channel: a back-to-back
 *  chaining island would otherwise win the tick-head CAS on every pass. */
class IslandUnitClaimInterestYieldTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void ordinaryUnitYieldsWithoutClaimingWhileStatusInterestIsRaised() throws Exception {
        IslandRegistry.PIsland island = new IslandRegistry.PIsland(41L, 0L);
        island.statusClaimWanted = true;
        assertYieldsWithNoBody(island);
    }

    @Test
    void ordinaryUnitYieldsWithoutClaimingWhileAClaimWaiterIsAnnounced() throws Exception {
        IslandRegistry.PIsland island = new IslandRegistry.PIsland(42L, 0L);
        island.announceClaimInterest();
        assertYieldsWithNoBody(island);
        island.withdrawClaimInterest();
    }

    @Test
    void ordinaryUnitYieldsWithoutClaimingWhileAMainSyncServiceRequestStands() throws Exception {
        IslandRegistry.PIsland island = new IslandRegistry.PIsland(43L, 0L);
        island.mainSyncWanted = true;
        assertYieldsWithNoBody(island);
    }

    @Test
    void claimInterestIsACountSoNestedWaitersNeverDropOrStrandEachOther() {
        IslandRegistry.PIsland island = new IslandRegistry.PIsland(44L, 0L);
        island.announceClaimInterest();          // outer waiter
        island.announceClaimInterest();          // interleaved scope
        island.withdrawClaimInterest();          // interleaved scope ends first
        assertTrue(island.mainInterest(), "the outer waiter is still waiting");
        island.withdrawClaimInterest();
        assertFalse(island.mainInterest(), "no stale interest survives its last waiter");
        assertThrows(IllegalStateException.class, island::withdrawClaimInterest,
                "an unmatched withdrawal is a bug, not a silent negative count");
        assertFalse(island.mainInterest());
    }

    /** The unit takes the claim before it gives the queue flag back; a reader in between must not find it idle. */
    @Test
    void aStartingUnitIsAlwaysInFlight() throws Exception {
        IslandRegistry.PIsland island = new IslandRegistry.PIsland(45L, 0L);
        assertFalse(island.unitInFlight());
        AtomicInteger round = new AtomicInteger(), started = new AtomicInteger();
        int rounds = 300_000;
        Thread unit = new Thread(() -> {
            for (int i = 1; i <= rounds; i++) {
                while (round.get() < i) Thread.onSpinWait();
                island.unitClaim.set(true);
                island.submitQueued.set(false);
                started.set(i);
            }
        }, "unit");
        unit.setDaemon(true);
        unit.start();
        int idle = 0;
        for (int i = 1; i <= rounds; i++) {
            island.submitQueued.set(true);
            island.unitClaim.set(false);
            round.set(i);
            while (started.get() < i) if (!island.unitInFlight()) idle++;
        }
        unit.join(10_000L);
        assertEquals(0, idle);
    }

    private static void assertYieldsWithNoBody(IslandRegistry.PIsland island) throws Exception {
        RegionizedServer runtime = (RegionizedServer) unsafe().allocateInstance(RegionizedServer.class);
        runtime.asyncActive = true;
        island.submitQueued.set(true);
        var receipt = new IslandTickUnit.AttemptReceipt();

        var publication = new IslandTickUnit.UnitPublication(runtime, island, receipt,
                island.logicalTick, false, Long.MIN_VALUE, 0L, null);
        publication.accept();
        publication.run();

        assertTrue(receipt.isDone());
        assertNull(receipt.failureOrNull());
        assertEquals(IslandTickUnit.AttemptOutcome.NO_BODY, receipt.outcome());
        assertFalse(island.unitClaim.get(), "the unit must not have taken the claim");
        assertFalse(island.submitQueued.get(), "the queue reservation is released for the retry");
        assertTrue(island.tryClaimAutonomousWork(), "nothing else was left claimed");
        island.unitClaim.set(false);
    }
}
