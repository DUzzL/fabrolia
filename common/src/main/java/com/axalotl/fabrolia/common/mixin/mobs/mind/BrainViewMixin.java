package com.axalotl.fabrolia.common.mixin.mobs.mind;

import com.axalotl.fabrolia.common.regions.MobMemories;
import com.axalotl.fabrolia.common.regions.MobTurn;
import com.axalotl.fabrolia.common.utils.PathDoorAccess;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.MemorySlot;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Map;

@Mixin(Brain.class)
abstract class BrainViewMixin implements MobMemories {
    @Shadow @Final private Map<MemoryModuleType<?>, MemorySlot<?>> memories;
    @Unique private LivingEntity fabrolia$mindOwner;
    @Unique private Slots fabrolia$slots;

    @Override
    public void fabrolia$bindMind(LivingEntity owner) { fabrolia$mindOwner = owner; }

    @Override
    public void fabrolia$publishSlots() {
        if (memories.isEmpty()) return;
        if (fabrolia$slots == null) fabrolia$slots = new Slots();
        fabrolia$slots.publish(memories);
    }

    @Override
    public void fabrolia$clearSlots() {
        if (fabrolia$slots != null) fabrolia$slots.clear();
    }

    @Override
    public boolean fabrolia$readsPeer() {
        return MobTurn.published(fabrolia$mindOwner) != null;
    }

    @Override
    public boolean fabrolia$hasLiveOwner() {
        LivingEntity owner = fabrolia$mindOwner;
        return owner != null && owner.isAlive() && owner.getBrain() == (Object) this;
    }

    @Override
    public PathDoorAccess.Step fabrolia$doorAtCut() {
        return fabrolia$slots == null ? null : fabrolia$slots.door();
    }

    @ModifyReturnValue(method = "getMemorySlotIfPresent", at = @At("RETURN"))
    private MemorySlot<?> fabrolia$readSlot(MemorySlot<?> live, MemoryModuleType<?> type) {
        return live != null && fabrolia$readsPeer() ? fabrolia$slots.read(type) : live;
    }

    @Unique
    private boolean fabrolia$writePeer() {
        return MobTurn.active() && fabrolia$mindOwner != null && !MobTurn.owns(fabrolia$mindOwner);
    }

    @Inject(method = "setMemoryInternal(Lnet/minecraft/world/entity/ai/memory/MemoryModuleType;Ljava/lang/Object;)V",
            at = @At("HEAD"), cancellable = true)
    private <T> void fabrolia$postMemory(MemoryModuleType<T> type, T value, CallbackInfo ci) {
        if (!fabrolia$writePeer()) return;
        LivingEntity owner = fabrolia$mindOwner;
        MobTurn.record(() -> owner.getBrain().setMemory(type, value));
        ci.cancel();
    }

    @Inject(method = "setMemoryInternal(Lnet/minecraft/world/entity/ai/memory/MemoryModuleType;Ljava/lang/Object;J)V",
            at = @At("HEAD"), cancellable = true)
    private <T> void fabrolia$postExpiringMemory(MemoryModuleType<T> type, T value, long expiry, CallbackInfo ci) {
        if (!fabrolia$writePeer()) return;
        LivingEntity owner = fabrolia$mindOwner;
        MobTurn.record(() -> owner.getBrain().setMemoryWithExpiry(type, value, expiry));
        ci.cancel();
    }

    @Inject(method = "eraseMemory", at = @At("HEAD"), cancellable = true)
    private void fabrolia$postErase(MemoryModuleType<?> type, CallbackInfo ci) {
        if (!fabrolia$writePeer()) return;
        LivingEntity owner = fabrolia$mindOwner;
        MobTurn.record(() -> owner.getBrain().eraseMemory(type));
        ci.cancel();
    }
}
