package com.axalotl.fabrolia.common.mixin.world;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.world.level.border.BorderChangeListener;
import net.minecraft.world.level.border.WorldBorder;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/**
 * Serialises the writes to the border's listeners. Vanilla uses a plain list, Lithium one shared {@code WeakHashMap}
 * that every ticking block entity registers in: parallel island ticks corrupted that map and a {@code put} never
 * returned. Both writes are rare; the border's hot position queries stay unlocked.
 */
@Mixin(value = WorldBorder.class, priority = 1500)
public abstract class WorldBorderMixin {

    @Unique
    private static final Object fabrolia$listenerLock = new Object();

    @WrapMethod(method = "addListener")
    private void fabrolia$syncAddListener(BorderChangeListener listener, Operation<Void> original) {
        synchronized (fabrolia$listenerLock) {
            original.call(listener);
        }
    }

    @WrapMethod(method = "removeListener")
    private void fabrolia$syncRemoveListener(BorderChangeListener listener, Operation<Void> original) {
        synchronized (fabrolia$listenerLock) {
            original.call(listener);
        }
    }
}
