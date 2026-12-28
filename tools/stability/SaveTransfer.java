package savecheck;

import com.axalotl.fabrolia.common.regions.IslandRegistry;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.RegionWorkerThread;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.storage.RegionFile;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.LevelResource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Fabric test mixins. One player at 0 -60 0 with one diamond in slot 0, empty chest at 1 -60 0.
 * Create the file 'transfer' to run a direct flushing save during this tick. Repeat for the reverse direction. */
public class SaveTransfer {
    private static final BlockPos CHEST = new BlockPos(1, -60, 0);
    private static IslandRegistry.PIsland owner;
    private static volatile CompletableFuture<Void> move;

    public static void delayUnit(MinecraftServer server) throws Exception {
        if (!Files.deleteIfExists(Path.of("transfer"))) return;
        owner = RegionScheduler.forLevel(server.overworld()).islandOwnerOfChunk(0L);
        owner.announceClaimInterest(); // Leave this tick due until the inventory has been captured.
    }

    public static void releaseUnit(MinecraftServer server) throws Exception {
        if (owner == null) return;
        move = new CompletableFuture<>();
        owner.withdrawClaimInterest();
        if (!owner.claimInterestAnnounced() && !RegionScheduler.forLevel(server.overworld()).currentThreadHoldsAllClaims()) {
            move.get(5, TimeUnit.SECONDS);
        }
    }

    public static void transfer(ServerPlayer player) {
        var request = move;
        if (request == null || request.isDone()) return;
        if (!(Thread.currentThread() instanceof RegionWorkerThread)) throw new AssertionError("not a worker");
        Container inventory = player.getInventory();
        Container chest = (Container) player.level().getBlockEntity(CHEST);
        boolean deposit = inventory.getItem(0).is(Items.DIAMOND);
        Container from = deposit ? inventory : chest, to = deposit ? chest : inventory;
        if (!to.isEmpty() || !from.getItem(0).is(Items.DIAMOND)) throw new AssertionError("bad transfer");
        to.setItem(0, from.removeItem(0, 1));
        chest.setChanged();
        System.out.println("DIAMOND transfer to " + (deposit ? "chest" : "player"));
        request.complete(null);
    }

    public static void save(MinecraftServer server) throws Exception {
        if (owner == null) return;
        if (!server.saveEverything(true, true, true)) throw new AssertionError("no world saved");
        owner = null;
        move.get(5, TimeUnit.SECONDS);
        var player = server.getPlayerList().getPlayers().getFirst();
        var file = server.getWorldPath(LevelResource.PLAYER_DATA_DIR).resolve(player.getStringUUID() + ".dat");
        var inventory = NbtIo.readCompressed(file, NbtAccounter.unlimitedHeap());
        var root = server.getWorldPath(LevelResource.ROOT);
        var dir = DimensionType.getStorageFolder(Level.OVERWORLD, root).resolve("region");
        var copy = Files.createTempDirectory(root, "copy");
        var path = Files.copy(dir.resolve("r.0.0.mca"), copy.resolve("r.0.0.mca"));
        try (var region = new RegionFile(new RegionStorageInfo("world", Level.OVERWORLD, "chunk"), path, copy, false);
             var stream = region.getChunkDataInputStream(new ChunkPos(0, 0))) {
            var chunk = NbtIo.read(stream);
            var chest = chunk.getListOrEmpty("block_entities").stream().map(t -> (CompoundTag) t)
                    .filter(t -> "minecraft:chest".equals(t.getStringOr("id", ""))).findFirst().orElseThrow();
            int held = diamonds(inventory, "Inventory"), stored = diamonds(chest, "Items");
            System.out.println("DIAMOND saved player=" + held + " chest=" + stored);
            if (held + stored != 1) throw new AssertionError("expected one saved diamond");
        } finally {
            Files.delete(path);
            Files.delete(copy);
        }
    }

    private static int diamonds(CompoundTag owner, String key) {
        return owner.getListOrEmpty(key).stream().map(t -> (CompoundTag) t)
                .filter(t -> "minecraft:diamond".equals(t.getStringOr("id", "")))
                .mapToInt(t -> t.getIntOr("count", 1)).sum();
    }
}
