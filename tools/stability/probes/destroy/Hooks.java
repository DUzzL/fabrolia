package probe.mixin;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import probe.BreakRace;

@Mixin(HopperBlockEntity.class)
class HopperHook {
    @Inject(method = "pushItemsTick", at = @At("HEAD"))
    private static void mine(Level level, BlockPos pos, BlockState state, HopperBlockEntity hopper, CallbackInfo ci) {
        BreakRace.tick(level, pos);
    }
}

@Mixin(Level.class)
class ReadHook {
    @Inject(method = "destroyBlock", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/block/state/BlockState;isAir()Z"))
    private void read(BlockPos pos, boolean drops, Entity source, int depth, CallbackInfoReturnable<Boolean> cir) {
        BreakRace.afterRead(pos);
    }
}

@Mixin(ServerLevel.class)
class SpawnHook {
    @Inject(method = "addFreshEntity", at = @At("RETURN"))
    private void spawn(Entity entity, CallbackInfoReturnable<Boolean> cir) {
        if (cir.getReturnValueZ()) BreakRace.spawned(entity);
    }
}
