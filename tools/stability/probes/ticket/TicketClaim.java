package probe.mixin;

import com.axalotl.fabrolia.common.regions.IslandCommands;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

/** Dedicated server probe: forceload the chunk and place a hopper at (4096,64,0). */
@Mixin(HopperBlockEntity.class)
class TicketClaim {
    @Unique private static volatile boolean started, joining, loaded;

    @Inject(method = "pushItemsTick", at = @At("HEAD"))
    private static void joinLoad(Level world, BlockPos pos, BlockState state, HopperBlockEntity hopper, CallbackInfo ci) {
        if (pos.getX() != 4096 || started || !(world instanceof ServerLevel level)) return;
        var owner = RegionScheduler.forLevel(level).islandOwnerOfChunk(ChunkPos.pack(pos));
        if (owner == null || !RegionScheduler.isOwningCoordinator(owner)) return;
        started = true;
        level.getServer().execute(() -> {
            joining = true;
            IslandCommands.mainClaim(owner);
            try {
                if (!loaded) throw new AssertionError("load did not complete before claim");
            } finally {
                IslandCommands.mainRelease(owner);
            }
            if (IslandCommands.mainHolds(owner)) throw new AssertionError("leaked claim");
            System.out.println("CLAIM_PASS ticket");
        });
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!joining || !owner.claimInterestAnnounced()) {
            if (System.nanoTime() > until) throw new AssertionError("Main never requested the claim");
            LockSupport.parkNanos(20_000);
        }
        System.out.println("PROBE_ticket joining under claim");
        level.getChunkSource().addTicketAndLoadWithRadius(TicketType.FORCED, ChunkPos.containing(pos), 0)
                .orTimeout(3, TimeUnit.SECONDS).join();
        loaded = true;
    }
}
