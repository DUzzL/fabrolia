package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.mixin.entity.FireworkRocketAttachmentAccessor;
import com.axalotl.fabrolia.common.mixin.world.LevelChunkMixin;
import com.axalotl.fabrolia.common.testsupport.TestSources;
import com.google.common.collect.ImmutableList;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.animal.pig.Pig;
import net.minecraft.world.entity.item.FallingBlockEntity;
import net.minecraft.world.entity.projectile.FireworkRocketEntity;
import net.minecraft.world.entity.projectile.FishingHook;
import net.minecraft.world.entity.projectile.arrow.Arrow;
import net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownEnderpearl;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.TheEndGatewayBlockEntity;
import net.minecraft.world.level.block.entity.TheEndPortalBlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;

import static com.axalotl.fabrolia.common.testsupport.TestSources.section;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.set;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.unsafe;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@link EntityStepReach}: ticks that reach another island or an End portal in one step run fenced. */
final class EntityStepReachTest {
    private static final Vec3 CENTRE = new Vec3(64.5, 64, 64.5); // middle of home's only cell

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void aStepIntoAnotherIslandIsFenced() throws Exception {
        Fixture f = new Fixture(Level.OVERWORLD);
        assertFalse(f.fenced(at(Arrow.class, CENTRE, new Vec3(3, 1, 0))), "a bow shot");
        assertFalse(f.fenced(at(Arrow.class, CENTRE, new Vec3(40, 0, -40))), "fast, but it stays at home");
        assertTrue(f.fenced(at(Arrow.class, CENTRE, new Vec3(600, 0, 0))), "a TNT cannon");
        assertTrue(f.fenced(at(Arrow.class, CENTRE, new Vec3(0, 0, -80))));
        assertTrue(f.fenced(at(Pig.class, CENTRE, new Vec3(0, 5, 300))), "it can press a plate there");
        assertTrue(f.fenced(at(Arrow.class, CENTRE, new Vec3(Double.NaN, 0, 0))));
        assertFalse(f.fenced(at(Arrow.class, CENTRE, new Vec3(0, -900, 0))), "straight down stays at home");
        f.region.domain = new EpochDomain();
        assertFalse(f.fenced(at(Arrow.class, CENTRE, new Vec3(600, 0, 0))), "global work has no island to leave");
    }

    @Test
    void aProjectileThatMeetsAGatewayIsFenced() throws Exception {
        Fixture f = new Fixture(Level.OVERWORLD);
        f.put(new TheEndGatewayBlockEntity(new BlockPos(67, 64, 64), Blocks.END_GATEWAY.defaultBlockState()));
        assertTrue(f.fenced(at(ThrownEnderpearl.class, CENTRE, new Vec3(1.5, 0, 0))));
        assertTrue(f.fenced(at(FallingBlockEntity.class, CENTRE.add(2.5, 3, 0), new Vec3(0, -2, 0))));
        assertFalse(f.fenced(at(ThrownEnderpearl.class, CENTRE, new Vec3(-1.5, 0, 0))), "it flies away");
        assertFalse(f.fenced(at(ThrownEnderpearl.class, CENTRE.add(0, 8, 0), new Vec3(1.5, 0, 0))), "over it");
        assertFalse(f.fenced(at(Pig.class, CENTRE.add(2, 0, 0), new Vec3(0.5, 0, 0))),
                "it uses the portal in its next tick, when usesDistantPortal sees it");
    }

    @Test
    void onlyTheExitPortalOfTheEndIsFenced() throws Exception {
        for (ResourceKey<Level> dimension : new ResourceKey[]{Level.OVERWORLD, Level.END}) {
            Fixture f = new Fixture(dimension);
            f.put(new ChestBlockEntity(new BlockPos(64, 62, 64), Blocks.CHEST.defaultBlockState()));
            assertFalse(f.fenced(at(ThrownEnderpearl.class, CENTRE, new Vec3(0, -1, 0))));
            f.put(new TheEndPortalBlockEntity(new BlockPos(64, 62, 64), Blocks.END_PORTAL.defaultBlockState()));
            assertTrue(f.fenced(at(ThrownEnderpearl.class, CENTRE, new Vec3(0, -1, 0))) == (dimension == Level.END),
                    "sand that falls into the End from the Overworld keeps its own path");
        }
    }

    /** The rocket of a gliding player who used /home would push that player from here and land beside them. */
    @Test
    void aRocketOrHookThatFollowsAnEntityToAnotherIslandIsFenced() throws Exception {
        Fixture f = new Fixture(Level.OVERWORLD);
        Pig passenger = (Pig) at(Pig.class, CENTRE, Vec3.ZERO);
        set(Entity.class, passenger, "level", f.runtime.level);
        Rocket rocket = (Rocket) at(Rocket.class, CENTRE, Vec3.ZERO);
        assertFalse(f.fenced(rocket), "a firework on the ground");
        rocket.pushed = passenger;
        FishingHook hook = (FishingHook) at(FishingHook.class, CENTRE, Vec3.ZERO);
        set(FishingHook.class, hook, "hookedIn", passenger);
        set(Entity.class, passenger, "chunkPosition", new ChunkPos(4, 4));
        assertFalse(f.fenced(rocket));
        assertFalse(f.fenced(hook));
        set(Entity.class, passenger, "chunkPosition", new ChunkPos(190, 4));
        assertTrue(f.fenced(rocket));
        assertTrue(f.fenced(hook));
        set(Entity.class, passenger, "chunkPosition", new ChunkPos(4, 4));
        set(Entity.class, passenger, "level", new Fixture(Level.NETHER).runtime.level);
        assertTrue(f.fenced(rocket), "it still jumps to the coordinates of the passenger");
    }

    @Test
    void theEntityTickAsksBeforeTheWorkerBody() throws Exception {
        String source = TestSources.fabroliaSource("common/regions/RegionizedServer.java");
        int known = source.indexOf("ParallelProcessor.exitsTheEnd(e)");
        int step = source.indexOf("EntityStepReach.needsFence(this, region, e)", known);
        int fenced = source.indexOf("RegionScheduler.queueMainSyncFencedTick(e,", step);
        int worker = source.indexOf("ParallelProcessor.tickEntity(lvl, e, true)", step);
        assertTrue(known > 0 && step > known && fenced > step && worker > fenced);
    }

    /** One fence for a volley, and nobody's completion edge inside it. */
    @Test
    void fencedTicksThatFollowEachOtherShareOneFence() throws Exception {
        String source = TestSources.fabroliaSource("common/regions/RegionScheduler.java");
        assertTrue(section(source, "private static boolean drainMainSyncBatched(", "\n    }\n")
                .contains("runFencedMainSyncs(queued);"));
        String share = section(source, "private static boolean nextSharesFence() {", "\n    }\n");
        assertTrue(share.contains("next.allIslandsFenced() && !next.awaitsGlobalJoin()")
                && share.contains("joinLateCopperTree(next) == next"));
        String run = section(source, "private static void runFencedMainSyncs(MainSyncTask first) {", "\n    }\n");
        int fence = run.indexOf("AsyncIslandPlayerTicks.runFencedMainMutation(");
        int next = run.indexOf("while (nextSharesFence()) runOneMainSync(MAIN_SYNC.poll());", fence);
        int cancel = run.indexOf("if (!started[0]) failure = cancelQueuedMainSync(first, failure);", next);
        int tails = run.indexOf("failure = runDeferredTails(tails, failure);", cancel);
        assertTrue(fence > 0 && next > fence && cancel > next && tails > cancel);
    }

    private static final class Fixture {
        final RegionizedServer runtime;
        final Region region;
        private final Map<BlockPos, BlockEntity> blockEntities = new HashMap<>();
        private final ChunkState state = new ChunkState();
        private final Chunk chunk;

        Fixture(ResourceKey<Level> dimension) throws Exception {
            ServerLevel level = (ServerLevel) unsafe().allocateInstance(ServerLevel.class);
            runtime = (RegionizedServer) unsafe().allocateInstance(RegionizedServer.class);
            ThreadedRegionizer regionizer = new ThreadedRegionizer(level, new RegionGrid(3));
            regionizer.owner = runtime;
            set(RegionizedServer.class, runtime, "level", level);
            set(RegionizedServer.class, runtime, "regionizer", regionizer);
            runtime.asyncActive = true;
            IslandRegistry.PIsland home = new IslandRegistry.PIsland(1L, 100L);
            home.level = level;
            Long2ObjectOpenHashMap<EpochDomain> cells = new Long2ObjectOpenHashMap<>();
            cells.put(regionizer.grid.keyFor(new ChunkPos(0, 0).pack()), home.domain);
            set(RegionizedServer.class, runtime, "cellDomainSnapshot", cells);
            region = (Region) unsafe().allocateInstance(Region.class);
            region.domain = home.domain;

            chunk = (Chunk) unsafe().allocateInstance(Chunk.class);
            chunk.all = blockEntities;
            Chunks chunks = (Chunks) unsafe().allocateInstance(Chunks.class);
            chunks.chunk = chunk;
            set(ServerLevel.class, level, "chunkSource", chunks);
            set(Level.class, level, "dimension", dimension);
        }

        void put(BlockEntity blockEntity) throws Exception {
            blockEntities.put(blockEntity.getBlockPos(), blockEntity);
            state.set(blockEntity);
            chunk.heldEndPortal = state.fabrolia$hasHeldEndPortal();
        }

        boolean fenced(Entity entity) throws Exception {
            set(Entity.class, entity, "level", runtime.level);
            return EntityStepReach.needsFence(runtime, region, entity);
        }
    }

    private static final class Rocket extends FireworkRocketEntity implements FireworkRocketAttachmentAccessor {
        LivingEntity pushed;

        private Rocket() {
            super(null, null);
        }

        @Override
        public LivingEntity fabrolia$attachedToEntity() {
            return pushed;
        }
    }

    /** The same chunk everywhere; the block positions decide. */
    private static final class Chunks extends ServerChunkCache {
        LevelChunk chunk;

        private Chunks() {
            super(null, null, null, null, null, null, 0, 0, false, null);
        }

        @Override
        public LevelChunk getChunkNow(int x, int z) {
            return chunk;
        }
    }

    private static final class Chunk extends LevelChunk implements EndPortalChunk {
        Map<BlockPos, BlockEntity> all;
        boolean heldEndPortal;

        private Chunk() {
            super(null, null);
        }

        @Override
        public Map<BlockPos, BlockEntity> getBlockEntities() {
            assertTrue(heldEndPortal, "a sorting system's hoppers are looked at for every falling block");
            return all;
        }

        @Override
        public boolean fabrolia$hasHeldEndPortal() {
            return heldEndPortal;
        }
    }

    private static final class ChunkState extends LevelChunkMixin {
        void set(BlockEntity blockEntity) throws Exception {
            Method note = LevelChunkMixin.class.getDeclaredMethod("fabrolia$noteEndPortal", BlockEntity.class, CallbackInfo.class);
            note.setAccessible(true);
            note.invoke(this, blockEntity, new CallbackInfo("setBlockEntity", false));
        }
    }

    private static Entity at(Class<? extends Entity> type, Vec3 position, Vec3 step) throws Exception {
        Entity entity = (Entity) unsafe().allocateInstance(type);
        set(Entity.class, entity, "passengers", ImmutableList.of());
        set(Entity.class, entity, "position", position);
        set(Entity.class, entity, "blockPosition", BlockPos.containing(position));
        set(Entity.class, entity, "deltaMovement", step);
        set(Entity.class, entity, "bb", new AABB(position.x - 0.125, position.y, position.z - 0.125,
                position.x + 0.125, position.y + 0.25, position.z + 0.125));
        return entity;
    }
}
