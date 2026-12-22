package com.axalotl.fabrolia.common.regions;

import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerTickRateManager;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;

import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.allocate;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.get;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.set;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * An integrated server opens world after world in one process. The second world has its own game
 * time and tick rate; regions off and on again inside one world keeps them.
 */
@Isolated
class ServerClockIsolationTest {
    private static final long MS = 1_000_000L;
    private static final long DEFAULT_PERIOD = 50 * MS;

    private long savedTarget;

    /** Counts the arrival scans of Main's publish ({@code MinecraftServer.getAllLevels}). */
    private static final class CountingLevels extends LinkedHashMap<ResourceKey<Level>, ServerLevel> {
        int scans;

        @Override
        public Collection<ServerLevel> values() {
            scans++;
            return super.values();
        }
    }

    private record World(MinecraftServer server, CountingLevels levels) {
        static World open(long period) throws Exception {
            MinecraftServer server = allocate(TestDedicatedServer.class);
            CountingLevels levels = new CountingLevels();
            set(MinecraftServer.class, server, "levels", levels);
            set(MinecraftServer.class, server, "tickRateManager", new ServerTickRateManager(server) {
                @Override
                public long nanosecondsPerTick() {
                    return period;
                }
            });
            return new World(server, levels);
        }

        void start() {
            RegionScheduler.adoptServerClocks(server);
        }

        int arrivalScansAt(long tick) {
            int before = levels.scans;
            PlayerTickOrder.markArrivals(server, tick);
            return levels.scans - before;
        }
    }

    @BeforeAll
    static void bootstrapMinecraft() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    @BeforeEach
    void save() {
        savedTarget = TemporalControl.globalIslandTargetNanos;
    }

    @AfterEach
    void restore() {
        PlayerTickOrder.reset();
        CommandLevelOrder.reset();
        TemporalControl.globalIslandTargetNanos = savedTarget;
    }

    private static IslandRegistry.PIsland island(long id, long completed) {
        IslandRegistry.PIsland island = new IslandRegistry.PIsland(id, 0L);
        island.logicalTick = completed;
        return island;
    }

    @Test
    void aYoungerWorldMarksArrivalsFromItsFirstTick() throws Exception {
        assumeTrue(PlayerTickOrder.ENABLED, "player order on (default)");
        World a = World.open(DEFAULT_PERIOD);
        a.start();
        PlayerTickOrder.noteObserver(island(1, 4_999_999));
        assertEquals(1, a.arrivalScansAt(5_000_000));
        assertEquals(0, a.arrivalScansAt(5_000_000), "once per Main tick");

        World b = World.open(DEFAULT_PERIOD);
        b.start();
        PlayerTickOrder.noteObserver(island(2, 99));
        assertEquals(1, b.arrivalScansAt(100), "world A's game time does not hide world B's arrivals");
    }

    @Test
    void anObserverOfTheClosedWorldIsNotWaitedFor() throws Exception {
        assumeTrue(PlayerTickOrder.ENABLED, "player order on (default)");
        World.open(DEFAULT_PERIOD).start();
        IslandRegistry.PIsland closed = island(1, 99);
        PlayerTickOrder.noteObserver(closed);
        IslandRegistry.PIsland players = island(2, 99);
        long now = closed.commandRunNanos + MS;
        assertTrue(PlayerTickOrder.pending(players, 100, now, false, false), "in its own world it is");

        World.open(DEFAULT_PERIOD).start();
        assertFalse(PlayerTickOrder.pending(players, 100, now, false, false),
                "it never publishes tick 100: every unit would park to the bound");
    }

    @Test
    void aNewServerStartsFromItsOwnTickRate() throws Exception {
        World.open(DEFAULT_PERIOD).start();
        TemporalControl.setGlobalRate(5.0F);
        assertEquals(200 * MS, TemporalControl.globalIslandTargetNanos);

        World.open(DEFAULT_PERIOD).start();
        assertEquals(DEFAULT_PERIOD, TemporalControl.globalIslandTargetNanos,
                "world A's /tick rate does not reach world B");

        World.open(25 * MS).start();
        assertEquals(25 * MS, TemporalControl.globalIslandTargetNanos,
                "a rate set before the scheduler start is the server's own");
    }

    @Test
    void aRestartOnTheSameServerKeepsItsTickRate() throws Exception {
        World a = World.open(DEFAULT_PERIOD);
        a.start();
        TemporalControl.setGlobalRate(5.0F);
        // Regions off: the stopped scheduler drops the islands, not the server's rate.
        PlayerTickOrder.reset();
        a.start();
        assertEquals(200 * MS, TemporalControl.globalIslandTargetNanos);
        TemporalControl.setGlobalRate(40.0F);
        assertEquals(25 * MS, TemporalControl.globalIslandTargetNanos);
    }

    @Test
    void aLiveRuntimeIsNeverReset() throws Exception {
        World.open(DEFAULT_PERIOD).start();
        TemporalControl.setGlobalRate(5.0F);
        World other = World.open(DEFAULT_PERIOD);
        Object previous = get(RegionScheduler.class, null, "lifecycleState");
        Object running = Arrays.stream(previous.getClass().getEnumConstants())
                .filter(value -> ((Enum<?>) value).name().equals("RUNNING"))
                .findFirst().orElseThrow();
        set(RegionScheduler.class, null, "lifecycleState", running);
        try {
            other.start();
            assertEquals(200 * MS, TemporalControl.globalIslandTargetNanos);
        } finally {
            set(RegionScheduler.class, null, "lifecycleState", previous);
        }
        other.start();
        assertEquals(DEFAULT_PERIOD, TemporalControl.globalIslandTargetNanos,
                "the refused adoption is not remembered");
    }
}
