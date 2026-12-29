package portalcheck;

import com.axalotl.fabrolia.common.regions.RegionWorkerThread;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.storage.RegionFile;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.LevelResource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** One player in a flat world. The only portal is at 1 -60 0. Arm after an initial flushing save. */
public class PortalSave {
    private static final BlockPos POS = new BlockPos(1, -60, 0);
    private static volatile CompletableFuture<Void> removal;

    public static void arm() throws Exception {
        if (Files.deleteIfExists(Path.of("remove-portal"))) removal = new CompletableFuture<>();
    }

    public static void remove(ServerPlayer player) {
        var change = removal;
        if (change == null || change.isDone()) return;
        if (!(Thread.currentThread() instanceof RegionWorkerThread)) throw new AssertionError("not an island tick");
        if (!player.level().getBlockState(POS).is(Blocks.NETHER_PORTAL)
                || !player.level().setBlock(POS, Blocks.AIR.defaultBlockState(), 2)) throw new AssertionError("missing portal");
        change.complete(null);
    }

    public static void save(MinecraftServer server) throws Exception {
        if (removal == null) return;
        removal.get(5, TimeUnit.SECONDS);
        removal = null;
        var root = DimensionType.getStorageFolder(Level.OVERWORLD, server.getWorldPath(LevelResource.ROOT));
        if (!hasPortal(read(root, "poi"))) throw new AssertionError("portal was never saved");
        if (!server.saveEverything(true, true, true)) throw new AssertionError("no world saved");
        var sections = read(root, "region").getListOrEmpty("sections");
        var section = sections.stream().map(t -> (CompoundTag) t).filter(s -> s.getByteOr("Y", (byte) 0) == -4)
                .findFirst().orElseThrow().getCompoundOrEmpty("block_states");
        var palette = section.getListOrEmpty("palette");
        if (palette.size() > 16) throw new AssertionError("expected four-bit flat section");
        int index = (int) (section.getLongArray("data").orElseThrow()[64] >>> 4) & 15;
        var block = BlockState.CODEC.parse(server.registryAccess().createSerializationContext(NbtOps.INSTANCE),
                palette.get(index)).getOrThrow();
        boolean portal = hasPortal(read(root, "poi"));
        System.out.println("PORTAL-CUT block=" + block + " poi=" + portal);
        if (!block.isAir() || portal) throw new AssertionError("portal record outlived its block");
    }

    private static boolean hasPortal(CompoundTag chunk) {
        return chunk.getCompoundOrEmpty("Sections").getCompoundOrEmpty("-4").getListOrEmpty("Records").stream()
                .anyMatch(t -> "minecraft:nether_portal".equals(((CompoundTag) t).getStringOr("type", "")));
    }

    private static CompoundTag read(Path root, String type) throws Exception {
        var copy = Files.createTempDirectory(root, "copy");
        var path = Files.copy(root.resolve(type).resolve("r.0.0.mca"), copy.resolve("r.0.0.mca"));
        try (var region = new RegionFile(new RegionStorageInfo("world", Level.OVERWORLD, type), path, copy, false);
             var stream = region.getChunkDataInputStream(ChunkPos.ZERO)) {
            return NbtIo.read(stream);
        } finally {
            Files.delete(path);
            Files.delete(copy);
        }
    }
}
