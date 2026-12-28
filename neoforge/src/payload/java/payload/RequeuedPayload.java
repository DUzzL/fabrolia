package payload;

import com.axalotl.fabrolia.common.regions.IslandCommands;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.RegionalPlayerEntityTicksV2;
import com.mojang.authlib.GameProfile;
import net.minecraft.core.BlockPos;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import net.neoforged.neoforge.network.handling.MainThreadPayloadHandler;
import net.neoforged.neoforge.network.handling.ServerPayloadContext;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

/** Dedicated dev server, fresh flat world. Compile this source root into the development mod only. */
@EventBusSubscriber(modid = "fabrolia")
public final class RequeuedPayload {
    private record Click() implements CustomPacketPayload {
        public Type<Click> type() { return new Type<>(Identifier.parse("test:click")); }
    }

    private static final BlockPos CHEST = new BlockPos(4, 64, 4);
    private static final BlockPos TARGET = new BlockPos(2048, 64, 0);
    private static boolean sent;
    private static volatile String result;

    @SubscribeEvent
    public static void start(ServerStartedEvent event) {
        RegionalPlayerEntityTicksV2.setEnabled(event.getServer(), false);
        var level = event.getServer().overworld();
        level.setChunkForced(0, 0, true);
        level.setChunkForced(128, 0, true);
        level.setBlockAndUpdate(CHEST, Blocks.CHEST.defaultBlockState());
    }

    @SubscribeEvent
    public static void tick(ServerTickEvent.Post event) {
        if (result != null || event.getServer().getTickCount() > 300) {
            System.out.println("REGRESSION " + (result == null ? "TIMEOUT" : result));
            event.getServer().halt(false);
            return;
        }
        ServerLevel level = event.getServer().overworld();
        var runtime = RegionScheduler.forLevel(level);
        if (sent || !runtime.asyncActive || RegionalPlayerEntityTicksV2.enabled()) return;
        var menu = runtime.islandOwnerOfChunk(ChunkPos.pack(CHEST));
        var remote = runtime.islandOwnerOfChunk(ChunkPos.pack(TARGET));
        if (menu == null || remote == null || menu == remote) return;
        var cookie = CommonListenerCookie.createInitial(new GameProfile(UUID.randomUUID(), "ShopProbe"), false);
        var player = new ServerPlayer(event.getServer(), level, cookie.gameProfile(), cookie.clientInformation());
        player.connection = new ServerGamePacketListenerImpl(event.getServer(), new Connection(PacketFlow.SERVERBOUND),
                player, cookie);
        player.setPos(4, 64, 5);
        // An unanchored menu deliberately takes the global fence. Open a real local chest instead.
        player.openMenu((ChestBlockEntity) level.getBlockEntity(CHEST)).orElseThrow();
        sent = true;
        var packet = new Click();
        var context = new ServerPayloadContext(player.connection, packet.type().id());
        var handler = new MainThreadPayloadHandler<Click>((payload, ctx) -> {
            boolean ownsMenu = IslandCommands.mainHolds(menu);
            var claimed = new CompletableFuture<Void>();
            var done = new CompletableFuture<Boolean>();
            Thread.startVirtualThread(() -> {
                long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                while (!remote.tryClaimAutonomousWork()) {
                    if (System.nanoTime() > end) return;
                    LockSupport.parkNanos(20_000);
                }
                claimed.complete(null);
                while (!remote.claimInterestAnnounced() && result == null && System.nanoTime() < end) {
                    LockSupport.parkNanos(20_000);
                }
                boolean waiting = remote.claimInterestAnnounced();
                remote.unitClaim.set(false);
                done.complete(waiting);
            });
            claimed.orTimeout(4, TimeUnit.SECONDS).join();
            boolean placed = level.setBlockAndUpdate(TARGET, Blocks.STONE.defaultBlockState());
            boolean ownsBlock = IslandCommands.mainHolds(remote);
            result = ownsMenu && placed && ownsBlock && done.orTimeout(4, TimeUnit.SECONDS).join()
                    ? "PASS" : "FAIL menu=" + ownsMenu + " placed=" + placed + " target=" + ownsBlock;
        });
        Thread.startVirtualThread(() -> handler.handle(packet, context));
    }
}
