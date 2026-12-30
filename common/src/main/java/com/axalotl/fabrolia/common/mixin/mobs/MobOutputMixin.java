package com.axalotl.fabrolia.common.mixin.mobs;

import com.axalotl.fabrolia.common.regions.CrowdRandom;
import com.axalotl.fabrolia.common.regions.MobEvent;
import com.axalotl.fabrolia.common.regions.MobTurn;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import io.netty.channel.ChannelFutureListener;
import net.minecraft.core.Holder;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.level.gameevent.vibrations.VibrationSystem;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = Level.class, priority = 1400)
abstract class MobLevelMixin implements CrowdRandom.SoundSource {
    @Shadow @Final private RandomSource soundSeedGenerator;

    @Override public RandomSource fabrolia$soundSeeds() { return soundSeedGenerator; }

    @ModifyExpressionValue(method = "playSound*", at = @At(value = "FIELD",
            target = "Lnet/minecraft/world/level/Level;soundSeedGenerator:Lnet/minecraft/util/RandomSource;"), require = 4)
    private RandomSource fabrolia$soundStream(RandomSource source) { return CrowdRandom.sounds(source); }
}

@Mixin(ServerLevel.class)
abstract class MobOutputMixin {
    @Inject(method = "playSeededSound(Lnet/minecraft/world/entity/Entity;DDDLnet/minecraft/core/Holder;Lnet/minecraft/sounds/SoundSource;FFJ)V",
            at = @At("HEAD"), cancellable = true)
    private void fabrolia$sound(Entity except, double x, double y, double z, Holder<SoundEvent> sound,
                                SoundSource category, float volume, float pitch, long seed, CallbackInfo ci) {
        if (!MobTurn.active()) return;
        ServerLevel level = (ServerLevel) (Object) this;
        MobTurn.record(() -> level.playSeededSound(except, x, y, z, sound, category, volume, pitch, seed));
        ci.cancel();
    }

    @Inject(method = "playSeededSound(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/entity/Entity;Lnet/minecraft/core/Holder;Lnet/minecraft/sounds/SoundSource;FFJ)V",
            at = @At("HEAD"), cancellable = true)
    private void fabrolia$entitySound(Entity except, Entity source, Holder<SoundEvent> sound,
                                      SoundSource category, float volume, float pitch, long seed, CallbackInfo ci) {
        if (!MobTurn.active()) return;
        ServerLevel level = (ServerLevel) (Object) this;
        MobTurn.record(() -> level.playSeededSound(except, source, sound, category, volume, pitch, seed));
        ci.cancel();
    }

    @Inject(method = "gameEvent", at = @At("HEAD"), cancellable = true)
    private void fabrolia$event(Holder<GameEvent> event, Vec3 point, GameEvent.Context context, CallbackInfo ci) {
        if (!MobTurn.active()) return;
        MobEvent.record((ServerLevel) (Object) this, event, point, context);
        ci.cancel();
    }

    @Inject(method = "broadcastEntityEvent", at = @At("HEAD"), cancellable = true)
    private void fabrolia$animation(Entity entity, byte event, CallbackInfo ci) {
        if (!MobTurn.active()) return;
        ServerLevel level = (ServerLevel) (Object) this;
        MobTurn.record(() -> level.broadcastEntityEvent(entity, event));
        ci.cancel();
    }
}

@Mixin(ServerChunkCache.class)
abstract class MobTrackingMixin {
    @Inject(method = "sendToTrackingPlayers", at = @At("HEAD"), cancellable = true)
    private void fabrolia$send(Entity actor, Packet<? super ClientGamePacketListener> packet, CallbackInfo ci) {
        if (!MobTurn.active()) return;
        ServerChunkCache cache = (ServerChunkCache) (Object) this;
        MobTurn.record(() -> cache.sendToTrackingPlayers(actor, packet));
        ci.cancel();
    }

    @Inject(method = "sendToTrackingPlayersAndSelf", at = @At("HEAD"), cancellable = true)
    private void fabrolia$sendAndSelf(Entity actor, Packet<? super ClientGamePacketListener> packet, CallbackInfo ci) {
        if (!MobTurn.active()) return;
        ServerChunkCache cache = (ServerChunkCache) (Object) this;
        MobTurn.record(() -> cache.sendToTrackingPlayersAndSelf(actor, packet));
        ci.cancel();
    }
}

@Mixin(ServerCommonPacketListenerImpl.class)
abstract class MobPacketMixin {
    // Includes particles: vanilla still tests recipient range and returns the real count.
    @Inject(method = "send(Lnet/minecraft/network/protocol/Packet;Lio/netty/channel/ChannelFutureListener;)V",
            at = @At("HEAD"), cancellable = true)
    private void fabrolia$send(Packet<?> packet, ChannelFutureListener listener, CallbackInfo ci) {
        if (!MobTurn.active()) return;
        ServerCommonPacketListenerImpl recipient = (ServerCommonPacketListenerImpl) (Object) this;
        MobTurn.record(() -> recipient.send(packet, listener));
        ci.cancel();
    }
}

@Mixin(VibrationSystem.User.class)
interface MobVibrationMixin {
    @WrapOperation(method = "isValidVibration", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/Entity;isSpectator()Z"))
    private boolean fabrolia$spectator(Entity actor, Operation<Boolean> original, @Local(argsOnly = true) GameEvent.Context context) {
        MobEvent event = MobEvent.replay(context);
        return event == null ? original.call(actor) : event.spectator();
    }

    @WrapOperation(method = "isValidVibration", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/Entity;isSteppingCarefully()Z"))
    private boolean fabrolia$careful(Entity actor, Operation<Boolean> original, @Local(argsOnly = true) GameEvent.Context context) {
        MobEvent event = MobEvent.replay(context);
        return event == null ? original.call(actor) : event.careful();
    }

    @WrapOperation(method = "isValidVibration", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/Entity;dampensVibrations()Z"))
    private boolean fabrolia$dampens(Entity actor, Operation<Boolean> original, @Local(argsOnly = true) GameEvent.Context context) {
        MobEvent event = MobEvent.replay(context);
        return event == null ? original.call(actor) : event.dampens();
    }
}
