package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import com.google.common.collect.ImmutableList;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An island that parted from another one and comes back must not lose an entity or player tick. */
class IslandRejoinTickMarkTest {

    @BeforeAll
    static void bootstrap() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    private static final class Tnt extends PrimedTnt implements RegionKeyed {
        private long mark = Long.MIN_VALUE;
        private long key;
        private ChunkPos chunk;

        private Tnt() {
            super(null, 0, 0, 0, null);
        }

        @Override
        public long fabrolia$getRegionKey() {
            return key;
        }

        @Override
        public void fabrolia$setRegionKey(long key) { this.key = key; }

        @Override
        public ChunkPos chunkPosition() { return chunk; }

        @Override
        public boolean fabrolia$tryMarkRegionTick(long token) {
            if (RegionKeyed.hasHadTick(mark, token)) return false;
            mark = token;
            return true;
        }

        @Override
        public boolean fabrolia$carryRegionTickMark(long expectedFrom, long newToken) {
            if (mark != expectedFrom) return false;
            mark = newToken;
            return true;
        }
    }

    private static boolean tick(Tnt tnt, EpochDomain domain) {
        domain.beginEntityPhase();
        return tnt.fabrolia$tryMarkRegionTick(domain.tickToken());
    }

    @Test
    void anEntityOfAnIslandOneUnitAheadKeepsItsNextTick() throws Exception {
        EpochDomain rest = new IslandRegistry.PIsland(1L, 100L).domain;
        EpochDomain parted = new IslandRegistry.PIsland(2L, 100L).domain;
        rest.beginEntityPhase();
        parted.adoptTickIdentityFrom(rest);
        Region region = new Region(null, 0L);
        Tnt tnt = TestUnsafe.allocate(Tnt.class);
        tnt.setId(7);
        tnt.mark = rest.tickToken();
        region.entities.add(tnt);
        region.domain = parted;

        assertTrue(tick(tnt, parted));
        assertTrue(tick(tnt, parted));
        rest.beginEntityPhase();
        RegionizedServer.carryTickMarks(region, rest);
        assertFalse(tnt.fabrolia$tryMarkRegionTick(rest.tickToken()), "the finished phase is not repeated");
        assertTrue(tick(tnt, rest), "the survivor's next unit ticks it");
    }

    @Test
    void aFencedArrivalKeepsItsAlreadyConsumedTicksAcrossAnEqualClockMerge() throws Exception {
        for (int lead = 1; lead < MainClock.OVERLOAD_LAG; lead++) {
            RegionizedServer server = new RegionizedServer(TickDomainsProductionPathTest.TestLevel.alloc(),
                    new RegionGrid(2));
            Region ahead = region(server, 0, at(1, 100 + lead));
            Region behind = region(server, 4, at(2, 100));
            EpochDomain survivor = at(3, 100);
            Tnt moved = tnt(server, 1, 0);
            Tnt unmarked = tnt(server, 2, 0);
            assertTrue(moved.fabrolia$tryMarkRegionTick(ahead.domain.tickToken()));

            move(server, moved, 4);
            move(server, unmarked, 4);
            RegionizedServer.carryTickMarks(behind, survivor);

            for (int unit = 1; unit <= lead; unit++) {
                survivor.beginEntityPhase();
                assertFalse(moved.fabrolia$tryMarkRegionTick(survivor.tickToken()),
                        "a merged arrival must not repeat its already consumed unit " + unit + " of " + lead);
                assertTrue(unmarked.fabrolia$tryMarkRegionTick(survivor.tickToken()),
                        "moving a never-ticked entity must not skip its tick");
            }
            assertTrue(tick(moved, survivor), "the first unconsumed unit must admit the arrival");
        }
    }

    @Test
    void aSecondFencedMoveKeepsOnlyTheUnspentIntervalWithinTheLagBound() throws Exception {
        for (int initialLead : new int[]{2, 4}) {
            RegionizedServer server = new RegionizedServer(TickDomainsProductionPathTest.TestLevel.alloc(),
                    new RegionGrid(2));
            Region ahead = region(server, 0, at(1, 100 + initialLead));
            region(server, 4, at(2, 100));
            Region target = region(server, 8, at(3, 99));
            Tnt moved = tnt(server, 1, 0);
            assertTrue(moved.fabrolia$tryMarkRegionTick(ahead.domain.tickToken()));
            move(server, moved, 4);
            move(server, moved, 8);

            int held = initialLead + 1 < MainClock.OVERLOAD_LAG ? initialLead + 1 : 0;
            for (int unit = 0; unit < held; unit++) {
                assertFalse(tick(moved, target.domain), "a second teleport must carry the first teleport's mark");
            }
            assertTrue(tick(moved, target.domain), "an arrival must tick after the mark or on an overloaded target");
        }
    }

    @Test
    void returningToTheAlreadyAheadIslandDoesNotSkipItsNextPhase() throws Exception {
        RegionizedServer server = new RegionizedServer(TickDomainsProductionPathTest.TestLevel.alloc(),
                new RegionGrid(2));
        EpochDomain ahead = at(1, 101);
        region(server, 0, ahead);
        Region behind = region(server, 4, at(2, 100));
        Tnt moved = tnt(server, 1, 0);
        assertTrue(moved.fabrolia$tryMarkRegionTick(ahead.tickToken()));
        move(server, moved, 4);

        RegionizedServer.carryTickMarks(behind, ahead);
        ahead.unitGameTime = 102;
        assertTrue(tick(moved, ahead), "the surviving island still owes this entity phase 102");
    }

    @Test
    void aSecondMoveThroughAnIslandBeforeItsFirstPhaseKeepsTheConsumedTick() throws Exception {
        RegionizedServer server = new RegionizedServer(TickDomainsProductionPathTest.TestLevel.alloc(),
                new RegionGrid(2));
        EpochDomain ahead = at(1, 101);
        region(server, 0, ahead);
        region(server, 4, new IslandRegistry.PIsland(2, 100).domain);
        EpochDomain target = at(3, 100);
        region(server, 8, target);
        Tnt moved = tnt(server, 1, 0);
        assertTrue(moved.fabrolia$tryMarkRegionTick(ahead.tickToken()));
        move(server, moved, 4);
        move(server, moved, 8);

        target.unitGameTime = 101;
        assertFalse(tick(moved, target), "crossing a newborn island must not repeat phase 101");
        target.unitGameTime = 102;
        assertTrue(tick(moved, target));
    }

    private static EpochDomain at(long id, long logicalTick) {
        EpochDomain domain = new IslandRegistry.PIsland(id, logicalTick).domain;
        domain.unitGameTime = logicalTick;
        domain.beginEntityPhase();
        return domain;
    }

    private static Region region(RegionizedServer server, int chunkX, EpochDomain domain) {
        Region region = server.regionizer().regionForChunk(ChunkPos.pack(chunkX, 0));
        region.domain = domain;
        return region;
    }

    private static Tnt tnt(RegionizedServer server, int id, int chunkX) throws Exception {
        Tnt tnt = TestUnsafe.allocate(Tnt.class);
        TestUnsafe.setUnchecked(Entity.class, tnt, "passengers", ImmutableList.of());
        TestUnsafe.setUnchecked(Entity.class, tnt, "level", server.level);
        tnt.setId(id);
        tnt.mark = Long.MIN_VALUE;
        tnt.chunk = new ChunkPos(chunkX, 0);
        server.indexAdd(tnt);
        return tnt;
    }

    private static void move(RegionizedServer server, Tnt tnt, int chunkX) {
        tnt.chunk = new ChunkPos(chunkX, 0);
        server.reindexTeleportedTree(tnt);
        assertEquals(server.regionizer().grid.keyFor(tnt.chunk.pack()), tnt.key);
    }
}
