package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import com.mojang.serialization.Lifecycle;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ReloadableServerRegistries;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.flag.FeatureFlagSet;
import net.minecraft.world.flag.FeatureFlags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.levelgen.structure.BuiltinStructures;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A partitioned tick function with a {@code structures} location predicate reads referenced
 * {@link ChunkStatus#STRUCTURE_STARTS} chunks up to 8 chunks away, which can lie outside the
 * island's 4x4 cell plus halo. Other statuses remain guarded.
 */
@Isolated
final class StructurePredicateScopeTest {

    @Test
    void structurePredicateMayReadForeignStartChunkWhileOtherForeignReadsFailStop() throws Exception {
        FunctionPlanFixture.bootstrap();
        Field lookupField = FunctionPlanFixture.class.getDeclaredField("lookup");
        lookupField.setAccessible(true);
        HolderLookup.Provider previousLookup = (HolderLookup.Provider) lookupField.get(null);
        Object previousOrphan = TestUnsafe.get(RegionScheduler.class, null, "orphanFatalFailure");
        try {
            Structure village = previousLookup.lookupOrThrow(Registries.STRUCTURE)
                    .getOrThrow(BuiltinStructures.VILLAGE_PLAINS).value();
            MappedRegistry<Structure> structures = new MappedRegistry<>(Registries.STRUCTURE, Lifecycle.stable());
            structures.register(BuiltinStructures.VILLAGE_PLAINS, village, RegistrationInfo.BUILT_IN);
            structures.bindAllTagsToEmpty();
            structures.freeze();
            HolderLookup.Provider patchedLookup = HolderLookup.Provider.create(Stream.concat(
                    previousLookup.listRegistries().filter(r -> !r.key().equals(Registries.STRUCTURE)),
                    Stream.of(structures)));
            lookupField.set(null, patchedLookup);

            FunctionPlanFixture pack = new FunctionPlanFixture()
                    .function("pack:tick",
                            "execute as @e[type=marker] at @s if predicate pack:in_village run tag @s add village")
                    .tag("minecraft:tick", "pack:tick")
                    .predicate("pack:in_village",
                            "{\"type\":\"minecraft:location_check\",\"predicate\":{\"structures\":\"minecraft:village_plains\"}}");
            FunctionPlan plan = pack.plan();
            FunctionPlan.RootPlan root = plan.tickRoots.getFirst();
            assertTrue(root.partitioned(), () -> "expected PARTITION: " + root.blocking());

            // Island core cell [0,0] (chunks 0..3) plus halo cells [-1..1,-1..1] (chunks -4..7).
            // Mob stands at chunk [3,0]; referenced start chunk [8,0] is 5 chunks away and unowned.
            ProbeLevel level = TestUnsafe.allocate(ProbeLevel.class);
            RegionizedServer rs = TestUnsafe.allocate(RegionizedServer.class);
            TestUnsafe.set(RegionizedServer.class, rs, "level", level);
            TestUnsafe.set(RegionizedServer.class, rs, "regionizer",
                    new ThreadedRegionizer(level, new RegionGrid(RegionGrid.DEFAULT_SHIFT)));
            IslandRegistry registry = new IslandRegistry();
            registry.applyRebuildCells(List.of(new LongArrayList(new long[]{0L})), 100L);
            IslandRegistry.PIsland island = registry.byCell(0L);
            Long2ObjectOpenHashMap<EpochDomain> cells = new Long2ObjectOpenHashMap<>();
            for (int x = -1; x <= 1; x++) {
                for (int z = -1; z <= 1; z++) cells.put((x & 0xFFFFFFFFL) | (z & 0xFFFFFFFFL) << 32, island.domain);
            }
            TestUnsafe.set(RegionizedServer.class, rs, "cellDomainSnapshot", cells);

            ProbeServer server = TestUnsafe.allocate(ProbeServer.class);
            server.registries = new ReloadableServerRegistries.Holder(patchedLookup);
            TestUnsafe.set(MinecraftServer.class, server, "scoreboard", new ServerScoreboard(server));
            TestUnsafe.set(ServerLevel.class, level, "server", server);
            level.rules = new GameRules(FeatureFlagSet.of());
            level.registries = new RegistryAccess.ImmutableRegistryAccess(List.of(structures));
            level.manager = new StructureManager(level, null, null);
            level.chunks = new HashMap<>();
            level.read = new ArrayList<>();
            level.chunks.put(ChunkPos.pack(3, 0),
                    chunk(Map.of(village, new LongOpenHashSet(new long[]{ChunkPos.pack(8, 0)}))));
            level.chunks.put(ChunkPos.pack(8, 0), chunk(Map.of()));

            Entity mob = new Marker(EntityTypes.MARKER, level);
            mob.setPos(3 * 16 + 8, 64, 8);
            FunctionPartition real = FunctionPartition.island(rs, island);
            assertTrue(real.ownsChunk(level, 3, 0));
            assertFalse(real.ownsChunk(level, 8, 0));

            CommandSourceStack source = new CommandSourceStack(CommandSource.NULL, Vec3.ZERO, Vec2.ZERO, level,
                    PermissionSet.ALL_PERMISSIONS, Component.literal("Server"), server).withSuppressedOutput();
            FunctionAnalyzer.activateInitial(FunctionAnalyzer.emptyPrepared(), plan);
            FunctionPartition.Pass pass = new TestPartition(real, List.of(mob)).open(1, false);

            IslandFunctionHead.runPassLines(plan,
                    List.of(new IslandFunctionHead.Step(root, root.lines().getFirst())), source, pass, server);
            assertTrue(level.read.contains("[3,0] " + ChunkStatus.STRUCTURE_REFERENCES));
            assertTrue(level.read.contains("[8,0] " + ChunkStatus.STRUCTURE_STARTS));
            RegionScheduler.throwWorkerFailureIfAny();

            // Non-start statuses on unowned chunks still fail-stop inside the scope.
            assertThrows(IllegalStateException.class, () -> IslandFunctionScope.run(real, () ->
                    IslandFunctionScope.checkChunk(level, 8, 0, ChunkStatus.FULL)));
        } finally {
            FunctionAnalyzer.clear();
            TestUnsafe.set(RegionScheduler.class, null, "orphanFatalFailure", previousOrphan);
            lookupField.set(null, previousLookup);
        }
    }

    private static ChunkAccess chunk(Map<Structure, ?> references) throws Exception {
        ProtoChunk chunk = TestUnsafe.allocate(ProtoChunk.class);
        for (Field f : ChunkAccess.class.getDeclaredFields()) {
            if (f.getName().equals("structureStarts")) {
                TestUnsafe.set(ChunkAccess.class, chunk, f.getName(), new HashMap<>());
            }
            if (f.getName().equals("structuresRefences")
                    || f.getName().equals("structuresReferences")
                    || f.getName().equals("structureReferences")) {
                TestUnsafe.set(ChunkAccess.class, chunk, f.getName(), new HashMap<>(references));
            }
        }
        return chunk;
    }

    private static final class TestPartition extends FunctionPartition {
        private final FunctionPartition real;
        private final List<Entity> members;

        TestPartition(FunctionPartition real, List<Entity> members) {
            this.real = real;
            this.members = members;
        }

        @Override protected List<Entity> candidates() { return members; }
        @Override public boolean owns(Entity entity) { return members.contains(entity); }
        @Override public boolean ownsChunk(ServerLevel level, int cx, int cz) { return real.ownsChunk(level, cx, cz); }
        @Override public String describe() { return real.describe(); }
        @Override protected long visibleOrder(Entity entity) { return entity.getId(); }
        @Override protected FunctionPassMark.Claim claim(Entity entity, long passId) {
            return FunctionPassMark.Claim.NEW;
        }
    }

    private static final class ProbeServer extends DedicatedServer {
        ReloadableServerRegistries.Holder registries;

        private ProbeServer() {
            super(null, null, null, null, null, null, null, null, null, null);
        }

        @Override public ReloadableServerRegistries.Holder reloadableRegistries() { return registries; }
    }

    private static final class ProbeLevel extends ServerLevel {
        GameRules rules;
        RegistryAccess registries;
        StructureManager manager;
        Map<Long, ChunkAccess> chunks;
        List<String> read;
        int nextId;

        private ProbeLevel() {
            super(null, null, null, null, null, null, List.of(), false);
        }

        @Override public long getGameTime() { return 10L; }
        @Override public GameRules getGameRules() { return rules; }
        @Override public FeatureFlagSet enabledFeatures() { return FeatureFlags.VANILLA_SET; }
        @Override public int getNextEntityId() { return ++nextId; }
        @Override public ResourceKey<Level> dimension() { return Level.OVERWORLD; }
        @Override public RegistryAccess registryAccess() { return registries; }
        @Override public StructureManager structureManager() { return manager; }
        @Override public boolean isLoaded(BlockPos pos) { return true; }

        @Override
        public ChunkAccess getChunk(int x, int z, ChunkStatus status, boolean load) {
            read.add("[" + x + "," + z + "] " + status);
            IslandFunctionScope.checkChunk(this, x, z, status);
            return chunks.get(ChunkPos.pack(x, z));
        }
    }
}
