package com.axalotl.fabrolia.common.mixin.crowd;

import com.axalotl.fabrolia.common.platform.PlatformUtils;
import com.axalotl.fabrolia.common.regions.crowd.CrowdGameEventLevel;
import com.axalotl.fabrolia.common.regions.crowd.CrowdPhase;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.level.gameevent.GameEventDispatcher;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(ServerLevel.class)
abstract class CrowdServerLevelEffectsMixin implements CrowdGameEventLevel {
    @Unique private final ListenerSections fabrolia$sections = new ListenerSections();
    @Unique private final boolean fabrolia$nativeEvents = PlatformUtils.isModLoaded("fabricloader");

    @Override
    public ListenerSections fabrolia$listenerSections() {
        return fabrolia$sections;
    }

    @WrapMethod(method = "addEntity(Lnet/minecraft/world/entity/Entity;)Z")
    private boolean fabrolia$admitEntity(Entity entity, Operation<Boolean> original) {
        return CrowdPhase.active() && !CrowdPhase.inExclusive()
                ? CrowdPhase.callOnCoordinator(() -> original.call(entity)) : original.call(entity);
    }

    @WrapOperation(method = "gameEvent", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/gameevent/GameEventDispatcher;post(Lnet/minecraft/core/Holder;Lnet/minecraft/world/phys/Vec3;Lnet/minecraft/world/level/gameevent/GameEvent$Context;)V"))
    private void fabrolia$dispatchGameEvent(GameEventDispatcher dispatcher, Holder<GameEvent> event, Vec3 position,
                                           GameEvent.Context context, Operation<Void> original) {
        if (!CrowdPhase.active() || CrowdPhase.inExclusive()) {
            original.call(dispatcher, event, position, context);
        } else if (!fabrolia$nativeEvents || dispatcher.getClass() != GameEventDispatcher.class
                || fabrolia$sections.mayReceive(Mth.floor(position.x()), Mth.floor(position.y()),
                        Mth.floor(position.z()), event.value().notificationRadius())) {
            // Stop before acquiring a registry monitor. Keep ServerLevel hooks even on an empty scan.
            CrowdPhase.runOnCoordinator(() -> original.call(dispatcher, event, position, context));
        }
    }
}
