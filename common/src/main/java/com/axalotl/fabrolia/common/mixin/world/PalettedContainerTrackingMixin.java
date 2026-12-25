package com.axalotl.fabrolia.common.mixin.world;

import com.axalotl.fabrolia.common.parallelised.utils.WalkTypeCache;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Tells the caches derived from a section's blocks about every write. These four methods are the
 * only ones that change a container's contents, so writes that bypass the section are seen too.
 */
@Mixin(PalettedContainer.class)
public abstract class PalettedContainerTrackingMixin<T> implements WalkTypeCache.Container {
    // Written by the owner of the chunk only; block writes are ordered against its searches.
    @Unique private long fabrolia$stamp;
    @Unique private WalkTypeCache.Types fabrolia$types;
    @Unique private byte fabrolia$reach;

    @Shadow protected abstract T get(int index);

    @WrapMethod(method = "getAndSet(ILjava/lang/Object;)Ljava/lang/Object;")
    private T fabrolia$trackSwap(int index, T value, Operation<T> original) {
        T previous = original.call(index, value);
        WalkTypeCache.written(this, previous, value);
        return previous;
    }

    @WrapMethod(method = "set(ILjava/lang/Object;)V")
    private void fabrolia$trackSet(int index, T value, Operation<Void> original) {
        T previous = fabrolia$stamp != 0 ? get(index) : null;
        original.call(index, value);
        WalkTypeCache.written(this, previous, value);
    }

    @Inject(method = {"fillUnchecked", "read(Lnet/minecraft/network/FriendlyByteBuf;)V"}, at = @At("TAIL"))
    private void fabrolia$trackRewrite(CallbackInfo ci) {
        WalkTypeCache.rewritten(this);
    }

    @Override public long fabrolia$stamp() { return fabrolia$stamp; }
    @Override public void fabrolia$stamp(long stamp) { fabrolia$stamp = stamp; }
    @Override public WalkTypeCache.Types fabrolia$types() { return fabrolia$types; }
    @Override public void fabrolia$types(WalkTypeCache.Types types) { fabrolia$types = types; }
    @Override public int fabrolia$reach() { return fabrolia$reach; }
    @Override public void fabrolia$reach(int reach) { fabrolia$reach = (byte) reach; }
}
