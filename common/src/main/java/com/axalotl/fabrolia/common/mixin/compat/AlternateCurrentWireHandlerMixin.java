package com.axalotl.fabrolia.common.mixin.compat;

import com.axalotl.fabrolia.common.compat.ThreadWireHandlers;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** See {@link ThreadWireHandlers}. Applied only with Alternate Current. */
@Pseudo
@Mixin(targets = "alternate.current.wire.WireHandler", remap = false)
public abstract class AlternateCurrentWireHandlerMixin implements ThreadWireHandlers.LevelHandler {

    @Unique
    private final Map<Thread, Object> fabrolia$threadHandlers = new ConcurrentHashMap<>();

    @Override
    public Map<Thread, Object> fabrolia$threadHandlers() {
        return this.fabrolia$threadHandlers;
    }
}
