package com.axalotl.fabrolia.common.mixin.c2me;

import com.axalotl.fabrolia.common.utils.FabroliaPoiLoadGate;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.SectionStorage;
import org.spongepowered.asm.mixin.Mixin;


/**
 * Runs C2ME's {@code c2me$unloadPoi} (which executes on the main-thread executor concurrent
 * with region workers) under {@code loadLock} via {@link FabroliaPoiLoadGate#fabrolia$unloadPoiColumn}.
 * A column lease covers unpack and query enumeration; conflicting unloads stay pending until
 * main's POI tick (skipping would leak because C2ME calls this once per downgrade).
 * Lock order: {@code loadLock -> storageRW.read/write}. Priority 2000 so C2ME's method exists
 * at apply time; cancelled by {@code MixinCanceller} when C2ME is absent.
 */
@Mixin(value = SectionStorage.class, priority = 2000)
public abstract class PoiUnloadGuardMixin<R, P> {

    @WrapMethod(method = "c2me$unloadPoi", remap = false)
    private void fabrolia$guardPoiUnload(ChunkPos pos, Operation<Void> original) {
        ((FabroliaPoiLoadGate) this).fabrolia$unloadPoiColumn(pos.pack(), () -> original.call(pos));
    }
}
