package com.axalotl.fabrolia.fabric.mixin.event;

import com.axalotl.fabrolia.fabric.compat.TickListeners;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/** See {@link TickListeners}. Optional: the class behind Fabric's events can change with any version. */
@Pseudo
@Mixin(targets = "net.fabricmc.fabric.impl.base.event.ArrayBackedEvent", remap = false)
public abstract class ArrayBackedEventMixin {

    @ModifyVariable(method = "register(Lnet/minecraft/resources/Identifier;Ljava/lang/Object;)V",
            at = @At("HEAD"), argsOnly = true, require = 0)
    private Object fabrolia$listenerInWindow(Object listener) {
        return TickListeners.inWindow(this, listener);
    }
}
