package com.axalotl.fabrolia.common.regions;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ChunkResult;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.field;

/** Loaded static footprints need no island topology; async footprints still do. */
@Isolated
class NetherStaticPreparationTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void staticFootprintRemainsReadyWithoutRequestingAnImpossibleIsland() throws Exception {
        try (Fixture fixture = new Fixture(false)) {
            assertTrue(fixture.request.readyToAttempt());
            fixture.request.footprint();
            assertTrue(fixture.request.readyToAttempt(),
                    "a paused compatibility transfer cannot wait for disabled island topology");
            fixture.request.footprint();
            assertTrue(fixture.request.readyToAttempt(), "rechecking the footprint must preserve progress");
        }
    }

    @Test
    void asyncFootprintStillRequiresOwnerPopulationBeforeAdmission() throws Exception {
        try (Fixture fixture = new Fixture(true)) {
            fixture.request.footprint();
            assertFalse(fixture.request.readyToAttempt(),
                    "normal worker transfer may not treat an ownerless cell as exclusive");
        }
    }

    @Test
    void unchangedRunningLoadDoesNotPauseWorkersUntilItCompletes() throws Exception {
        try (Fixture fixture = new Fixture(true)) {
            CompletableFuture<ChunkResult<ChunkAccess>> load = new CompletableFuture<>();
            fixture.loading.put(fixture.chunk, load);
            fixture.lastMainTurnWaitedOnlyForLoads();
            // Every worker attempt re-requires the ownerless cell's unchanged FULL anchor.
            fixture.request.footprint();
            fixture.request.footprint();
            assertTrue(fixture.request.awaitingMain(), "the transfer still waits for its chunk");
            assertFalse(fixture.request.wantsMainTurn(),
                    "a load Main already requested is no new Main work");
            load.complete(null);
            assertTrue(fixture.request.wantsMainTurn(), "its completion is the next Main progress point");
        }
    }

    @Test
    void newDemandStillTakesAMainTurnWhileALoadRuns() throws Exception {
        try (Fixture fixture = new Fixture(true)) {
            fixture.loading.put(new NetherPortalPreparation.ChunkRef(fixture.level, ChunkPos.pack(1, 1)),
                    new CompletableFuture<>());
            fixture.lastMainTurnWaitedOnlyForLoads();
            // The ownerless center has no FULL anchor yet: Main must add its ticket.
            fixture.required.clear();
            fixture.request.footprint();
            assertTrue(fixture.request.wantsMainTurn());
        }
    }

    /** With 4x4 cells the search square reaches past the halo of its center. */
    @Test
    void emptyCellsAwayFromTheCenterNeitherLoadNorWaitForAnIsland() throws Exception {
        try (Fixture fixture = new Fixture(true, 2)) {
            for (int z = -8; z <= 8; z++) for (int x = -8; x <= 8; x++)
                fixture.chunks.add(new NetherPortalPreparation.ChunkRef(fixture.level, ChunkPos.pack(x, z)));
            assertEquals(12 * 12, fixture.request.footprint().size(), "the center's cell and its halo");
            var loaded = new NetherPortalPreparation.ChunkRef(fixture.level, ChunkPos.pack(8, 8));
            fixture.runtime.regionizer().regionForGridKey(ChunkPos.pack(2, 2))
                    .applyFullChunkTransition(loaded.chunkKey(), true);
            assertTrue(fixture.request.footprint().contains(loaded), "a loaded chunk gets an island: the body waits for it");
            assertEquals(Set.of(fixture.chunk), fixture.required.keySet(), "only the center is loaded for ownership");
        }
    }

    @Test
    void borderChangeEndsALoadOnlyWait() throws Exception {
        try (Fixture fixture = new Fixture(true)) {
            fixture.loading.put(fixture.chunk, new CompletableFuture<>());
            fixture.lastMainTurnWaitedOnlyForLoads();
            fixture.request.footprint();
            assertFalse(fixture.request.wantsMainTurn());
            fixture.borders.put(fixture.level, new PortalBorderSnapshot(new WorldBorder()));
            assertTrue(fixture.request.wantsMainTurn(), "a moved search square needs a new Main turn");
        }
    }

    private static final class Fixture implements AutoCloseable {
        final Object oldActive = field(RegionScheduler.class, "active").get(null);
        final Object oldGrid = field(RegionScheduler.class, "grid").get(null);
        final ServerLevel level;
        final NetherPortalPreparation.Request request;
        final RegionizedServer runtime;
        final Map<ServerLevel, RegionizedServer> runtimes;
        final Map<ServerLevel, Object> borders;
        final NetherPortalPreparation.ChunkRef chunk;
        final Set<NetherPortalPreparation.ChunkRef> chunks;
        final Map<NetherPortalPreparation.ChunkRef, ChunkStatus> required;
        final Map<NetherPortalPreparation.ChunkRef, CompletableFuture<ChunkResult<ChunkAccess>>> loading =
                new LinkedHashMap<>();

        Fixture(boolean async) throws Exception {
            this(async, 3);
        }

        @SuppressWarnings("unchecked")
        Fixture(boolean async, int shift) throws Exception {
            sun.misc.Unsafe unsafe = (sun.misc.Unsafe) field(sun.misc.Unsafe.class, "theUnsafe").get(null);
            level = (ServerLevel) unsafe.allocateInstance(TestLevel.class);
            runtime = new RegionizedServer(level, new RegionGrid(shift));
            runtime.asyncActive = async;
            runtimes = (Map<ServerLevel, RegionizedServer>) field(RegionScheduler.class, "PER_LEVEL").get(null);
            borders = (Map<ServerLevel, Object>) field(NetherPortalPreparation.class, "BORDERS").get(null);
            request = (NetherPortalPreparation.Request) unsafe.allocateInstance(NetherPortalPreparation.Request.class);
            Object border = new PortalBorderSnapshot(new WorldBorder());
            field(NetherPortalPreparation.Request.class, "source").set(request, level);
            field(NetherPortalPreparation.Request.class, "destination").set(request, level);
            field(NetherPortalPreparation.Request.class, "sourcePosition").set(request, Vec3.ZERO);
            field(NetherPortalPreparation.Request.class, "center").set(request, BlockPos.ZERO);
            field(NetherPortalPreparation.Request.class, "border").set(request, border);
            chunk = new NetherPortalPreparation.ChunkRef(level, 0L);
            chunks = new LinkedHashSet<>(Set.of(chunk));
            field(NetherPortalPreparation.Request.class, "chunks").set(request, chunks);
            required = new LinkedHashMap<>(Map.of(chunk, ChunkStatus.FULL));
            field(NetherPortalPreparation.Request.class, "required").set(request, required);
            field(NetherPortalPreparation.Request.class, "loading").set(request, loading);
            field(NetherPortalPreparation.Request.class, "awaitedLoads").set(request, ConcurrentHashMap.newKeySet());
            runtimes.put(level, runtime);
            borders.put(level, border);
            field(RegionScheduler.class, "grid").set(null, new RegionGrid(shift));
            field(RegionScheduler.class, "active").setBoolean(null, true);
        }

        /** The state prepareMain leaves when its only misses were requested loads. */
        void lastMainTurnWaitedOnlyForLoads() throws ReflectiveOperationException {
            field(NetherPortalPreparation.Request.class, "waitingOnlyForLoads").setBoolean(request, true);
        }

        @Override public void close() throws ReflectiveOperationException {
            runtimes.remove(level);
            borders.remove(level);
            field(RegionScheduler.class, "active").set(null, oldActive);
            field(RegionScheduler.class, "grid").set(null, oldGrid);
        }
    }

    private static final class TestLevel extends ServerLevel {
        private TestLevel() { super(null, null, null, null, null, null, null, false); }
        @Override public ResourceKey<Level> dimension() { return Level.OVERWORLD; }
    }
}
