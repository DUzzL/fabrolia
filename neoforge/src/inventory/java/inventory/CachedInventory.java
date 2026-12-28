package inventory;

import com.axalotl.fabrolia.common.regions.ForeignMainWork;
import com.axalotl.fabrolia.common.regions.IslandCommands;
import com.axalotl.fabrolia.common.regions.RegionKeyed;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.common.util.FakePlayerFactory;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

/** Dedicated dev server, fresh flat world. Compile this source root into the development mod only. */
@EventBusSubscriber(modid = "fabrolia")
public final class CachedInventory {
    private static Inventory cached;

    @SubscribeEvent
    public static void start(ServerStartedEvent event) {
        var level = event.getServer().overworld();
        level.setChunkForced(0, 0, true);
        level.setChunkForced(128, 0, true);
        var player = FakePlayerFactory.getMinecraft(level);
        player.setPos(2050, 64, 4);
        level.addNewPlayer(player);
        cached = player.getInventory();
        cached.setItem(3, new ItemStack(Items.DIAMOND, 2));
    }

    @SubscribeEvent
    public static void tick(ServerTickEvent.Post event) {
        if (event.getServer().getTickCount() > 300) throw new AssertionError("no island");
        var level = event.getServer().overworld();
        var runtime = RegionScheduler.forLevel(level);
        var remote = runtime.islandOwnerOfCell(((RegionKeyed) cached.player).fabrolia$getRegionKey());
        if (!runtime.asyncActive || remote == null || remote == runtime.islandOwnerOfChunk(0)) return;
        ForeignMainWork.runEvent("shop", level, () ->
                level.setBlockAndUpdate(new BlockPos(1, 64, 1), Blocks.STONE.defaultBlockState()));
        if (!remote.tryClaimAutonomousWork()) return;
        var read = new CompletableFuture<Boolean>();
        var release = CompletableFuture.runAsync(() -> {
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (!read.isDone() && !remote.claimInterestAnnounced() && System.nanoTime() < end) {
                LockSupport.parkNanos(20_000);
            }
            remote.unitClaim.set(false);
        });
        ForeignMainWork.runEvent("shop", level, () -> {
            var stack = cached.getItem(3);
            read.complete(IslandCommands.mainHolds(remote));
            stack.shrink(1);
        });
        release.orTimeout(5, TimeUnit.SECONDS).join();
        System.out.println("REGRESSION " + (read.join() && cached.getItem(3).getCount() == 1
                ? "PASS" : "FAIL held before shrink=" + read.join()));
        event.getServer().halt(false);
    }
}
