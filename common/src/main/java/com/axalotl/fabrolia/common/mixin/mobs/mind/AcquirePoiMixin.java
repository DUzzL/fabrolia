package com.axalotl.fabrolia.common.mixin.mobs.mind;

import com.axalotl.fabrolia.common.regions.MobTurn;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.GlobalPos;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.entity.ai.behavior.AcquirePoi;
import net.minecraft.world.entity.ai.behavior.declarative.MemoryAccessor;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Optional;
import java.util.function.Predicate;

@Mixin(AcquirePoi.class)
abstract class AcquirePoiMixin {
    // The vanilla consumer discards take's result. A competing claim can now win after pathfinding.
    @Inject(method = "lambda$create$7", at = @At("HEAD"), cancellable = true)
    private static void fabrolia$claim(PoiManager manager, Predicate<Holder<PoiType>> type, BlockPos pos,
            MemoryAccessor<?, GlobalPos> memory, ServerLevel level, Optional<Byte> event, PathfinderMob actor,
            Long2ObjectMap<?> retries, Holder<PoiType> found, CallbackInfo ci) {
        if (!MobTurn.active()) return;
        MemoryAccess slot = (MemoryAccess) (Object) memory;
        // AssignProfessionFromJobSite consumes this memory later in the very same brain tick.
        boolean job = slot.fabrolia$type() == MemoryModuleType.POTENTIAL_JOB_SITE;
        if (job) MobTurn.gate("claim job");
        Runnable claim = () -> {
            if (!actor.isAlive() || actor.getBrain() != slot.fabrolia$brain()
                    || actor.getBrain().hasMemoryValue(slot.fabrolia$type())
                    || job && actor.getBrain().hasMemoryValue(MemoryModuleType.JOB_SITE)) return;
            if (manager.take(type, (actual, at) -> pos.equals(at) && found.equals(actual), pos, 1).isEmpty()) return;
            memory.set(GlobalPos.of(level.dimension(), pos));
            event.ifPresent(id -> level.broadcastEntityEvent(actor, id));
            retries.clear();
            level.debugSynchronizers().updatePoi(pos);
        };
        if (!MobTurn.record(claim)) claim.run();
        ci.cancel();
    }
}
