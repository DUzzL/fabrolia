package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import net.minecraft.world.entity.item.PrimedTnt;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.UUID;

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
        private long mark;

        private Tnt() {
            super(null, 0, 0, 0, null);
        }

        @Override
        public long fabrolia$getRegionKey() {
            return 0L;
        }

        @Override
        public void fabrolia$setRegionKey(long key) {}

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
}
