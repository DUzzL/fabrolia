package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.mixin.world.ServerLevelEntityManagerAccessor;
import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import net.minecraft.core.RegistryAccess;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.item.FallingBlockEntity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.entity.EntityLookup;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import net.minecraft.world.level.storage.SavedDataStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RestoredLandingSaveTest {
    private static final ChunkPos A = ChunkPos.ZERO;
    private static final ChunkPos B = new ChunkPos(2, 0);

    @Test
    void loadingTheOriginalChunkAfterASecondSaveDoesNotReleaseAnAirbornePredecessor(@TempDir Path dir)
            throws Exception {
        TickDomainsProductionPathTest.bootstrapMinecraft();
        UUID id = UUID.randomUUID();
        var snapshot = EndArrivalSavedData.emptySnapshot();
        var airborne = new CompoundTag();
        airborne.putLong("platform", A.pack());
        airborne.putLong("chunk", A.pack());
        airborne.putString("uuid", id.toString());
        snapshot.getListOrEmpty("airborne").add(airborne);
        try (var storage = new SavedDataStorage(dir, null, RegistryAccess.EMPTY)) {
            var level = level(storage);
            var predecessor = predecessor(level, id, A);
            level.loaded = A;
            var runtime = restore(level, snapshot);
            assertFalse(runtime.platformHandoff.mayFollow(A.pack(), 1L));
            predecessor.setPos(B.getMinBlockX() + 0.5, 100.0, B.getMinBlockZ() + 0.5);
            EndArrivalSavedData.capture(runtime);
            storage.saveAndJoin();
        }

        var file = dir.resolve("fabrolia/end_arrivals.dat");
        var saved = NbtIo.readCompressed(file, NbtAccounter.unlimitedHeap()).getCompoundOrEmpty("data");
        try (var storage = new SavedDataStorage(dir.resolve("restart"), null, RegistryAccess.EMPTY)) {
            var level = level(storage);
            level.loaded = A;
            var runtime = restore(level, saved);
            assertFalse(runtime.platformHandoff.mayFollow(A.pack(), 1L), "the moved predecessor is still loading");
            var predecessor = predecessor(level, id, B);
            level.loaded = B;
            assertFalse(runtime.platformHandoff.mayFollow(A.pack(), 1L), "the predecessor is still airborne");
            predecessor.discard();
            assertTrue(runtime.platformHandoff.mayFollow(A.pack(), 1L), "landing releases the platform");
        }
    }

    private static RegionizedServer restore(TestLevel level, CompoundTag snapshot) {
        level.storage.set(EndArrivalSavedData.TYPE, new EndArrivalSavedData(snapshot));
        var runtime = new RegionizedServer(level, new RegionGrid(RegionGrid.DEFAULT_SHIFT));
        EndArrivalSavedData.restoreInto(runtime);
        return runtime;
    }

    @SuppressWarnings("unchecked")
    private static TestLevel level(SavedDataStorage storage) throws Exception {
        var level = TestUnsafe.allocate(TestLevel.class);
        level.storage = storage;
        level.manager = new PersistentEntitySectionManager<>(Entity.class, null, null);
        // Model the entity-load boundary without starting disk reads or ticking the server.
        level.visible = (EntityLookup<Entity>) TestUnsafe.field(PersistentEntitySectionManager.class,
                "visibleEntityStorage").get(level.manager);
        return level;
    }

    private static FallingBlockEntity predecessor(TestLevel level, UUID id, ChunkPos chunk) {
        var entity = new FallingBlockEntity(EntityTypes.FALLING_BLOCK, level);
        entity.setUUID(id);
        entity.setPos(chunk.getMinBlockX() + 0.5, 100.0, chunk.getMinBlockZ() + 0.5);
        level.visible.add(entity);
        return entity;
    }

    private static final class TestLevel extends TickDomainsProductionPathTest.TestLevel
            implements ServerLevelEntityManagerAccessor {
        private int nextId;
        private ChunkPos loaded;
        private SavedDataStorage storage;
        private EntityLookup<Entity> visible;
        private PersistentEntitySectionManager<Entity> manager;

        @Override public int getNextEntityId() { return ++nextId; }
        @Override public boolean areEntitiesLoaded(long chunk) { return loaded.pack() == chunk; }
        @Override public SavedDataStorage getDataStorage() { return storage; }
        @Override public PersistentEntitySectionManager<Entity> fabrolia$entityManager() { return manager; }
    }
}
