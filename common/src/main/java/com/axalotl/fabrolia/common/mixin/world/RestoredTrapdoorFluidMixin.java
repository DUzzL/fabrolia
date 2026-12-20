package com.axalotl.fabrolia.common.mixin.world;

import com.axalotl.fabrolia.common.regions.PistonTrapdoorWaterAccess;
import com.mojang.logging.LogUtils;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.Fluids;
import org.slf4j.Logger;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerLevel.class)
abstract class RestoredTrapdoorFluidMixin implements PistonTrapdoorWaterAccess {
    @Unique private static final boolean FABROLIA_DEFER_PISTON_WATER =
            Boolean.getBoolean("fabrolia.deferPistonTrapdoorFluid");
    @Unique private static final boolean FABROLIA_TRACE_PISTON_WATER =
            Boolean.getBoolean("fabrolia.tracePistonTrapdoorFluid");
    @Unique private static final Logger FABROLIA_PISTON_WATER_LOG = LogUtils.getLogger();
    @Unique private final ConcurrentHashMap<Long, Restoration> fabrolia$restoredTrapdoors = new ConcurrentHashMap<>();
    @Unique private final AtomicLong fabrolia$nextPrune = new AtomicLong();

    @Unique
    private record Restoration(BlockState state, long restoredAt, long dueAt) {}

    @Override
    public void fabrolia$markRestoredTrapdoor(BlockPos pos, BlockState state, long tick, int normalDelay) {
        long prune = fabrolia$nextPrune.get();
        if (tick >= prune && fabrolia$nextPrune.compareAndSet(prune, tick + 200)) {
            // Leave slack for islands not yet caught up; validity still checks the local clock.
            long expired = tick - 200;
            fabrolia$restoredTrapdoors.entrySet().removeIf(e -> e.getValue().dueAt() < expired);
        }
        fabrolia$restoredTrapdoors.put(pos.asLong(), new Restoration(state, tick, tick + normalDelay));
    }

    @Inject(method = "tickFluid", at = @At("HEAD"), cancellable = true)
    private void fabrolia$deferInheritedWaterTick(BlockPos pos, Fluid fluid, CallbackInfo ci) {
        if (!FABROLIA_DEFER_PISTON_WATER || fluid != Fluids.WATER) return;
        long key = pos.asLong();
        Restoration restored = fabrolia$restoredTrapdoors.get(key);
        if (restored == null) return;
        ServerLevel level = (ServerLevel) (Object) this;
        long now = level.getGameTime();
        if (now < restored.restoredAt() || now >= restored.dueAt() || level.getBlockState(pos) != restored.state()) {
            fabrolia$restoredTrapdoors.remove(key, restored);
            return;
        }
        int remaining = (int) (restored.dueAt() - now);
        // The collected tick predates the new occupant. Retiming it lets the
        // horizontal alignment piston run before the brief waterlogging can
        // break the adjoining tripwire. Subsequent water ticks remain normal.
        fabrolia$restoredTrapdoors.remove(key, restored);
        level.scheduleTick(pos, fluid, remaining);
        if (FABROLIA_TRACE_PISTON_WATER) {
            FABROLIA_PISTON_WATER_LOG.info("Deferred inherited trapdoor water tick at {} by {} ticks", pos, remaining);
        }
        ci.cancel();
    }
}
