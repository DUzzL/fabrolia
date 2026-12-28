package click;

import com.axalotl.fabrolia.common.regions.IslandCommands;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.common.ServerboundCustomClickActionPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.common.util.FakePlayerFactory;
import net.neoforged.neoforge.event.entity.player.CustomClickActionEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

@EventBusSubscriber(modid = "fabrolia")
public final class DialogClick {
    private static final BlockPos TARGET = new BlockPos(2048, 64, 0);
    private static final Identifier CLICK = Identifier.parse("test:dialog");
    private static boolean scheduled;
    private static volatile String result;

    @SubscribeEvent
    public static void start(ServerStartedEvent event) {
        event.getServer().overworld().setChunkForced(128, 0, true);
    }

    @SubscribeEvent
    public static void tick(ServerTickEvent.Post event) {
        if (result != null || event.getServer().getTickCount() > 300) {
            System.out.println("REGRESSION " + (result == null ? "TIMEOUT" : result));
            event.getServer().halt(false);
            return;
        }
        var level = event.getServer().overworld();
        var runtime = RegionScheduler.forLevel(level);
        if (scheduled || !runtime.asyncActive || runtime.islandOwnerOfChunk(ChunkPos.pack(TARGET)) == null) return;
        var sender = FakePlayerFactory.getMinecraft(level);
        scheduled = true;
        // Dispatch from the packet queue, outside the tick event's own window.
        event.getServer().packetProcessor().scheduleIfPossible(() -> sender.connection.handleCustomClickAction(
                new ServerboundCustomClickActionPacket(CLICK, Optional.empty())));
    }

    @SubscribeEvent
    public static void click(CustomClickActionEvent event) {
        if (!event.getIdentifier().equals(CLICK)) return;
        event.setCanceled(true);
        var level = event.getPlayer().level();
        var target = RegionScheduler.forLevel(level).islandOwnerOfChunk(ChunkPos.pack(TARGET));
        var claimed = new CompletableFuture<Void>();
        var released = CompletableFuture.runAsync(() -> {
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (!target.tryClaimAutonomousWork()) {
                if (System.nanoTime() > end) throw new AssertionError("no free target");
                LockSupport.parkNanos(20_000);
            }
            claimed.complete(null);
            while (!target.claimInterestAnnounced() && result == null && System.nanoTime() < end) {
                LockSupport.parkNanos(20_000);
            }
            target.unitClaim.set(false);
        });
        claimed.orTimeout(5, TimeUnit.SECONDS).join();
        boolean wrote = level.setBlockAndUpdate(TARGET, Blocks.STONE.defaultBlockState());
        result = wrote && IslandCommands.mainHolds(target) ? "PASS" : "FAIL wrote=" + wrote + " without ownership";
        released.orTimeout(5, TimeUnit.SECONDS).join();
    }
}
