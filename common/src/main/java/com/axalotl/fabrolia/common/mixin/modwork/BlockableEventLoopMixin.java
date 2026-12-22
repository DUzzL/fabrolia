package com.axalotl.fabrolia.common.mixin.modwork;

import com.axalotl.fabrolia.common.regions.ForeignMainWork;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.util.thread.BlockableEventLoop;
import org.spongepowered.asm.mixin.Mixin;

import java.util.function.BooleanSupplier;

/** Code of other mods on Main waits, such as for a chunk. Meanwhile Main does other work. */
@Mixin(BlockableEventLoop.class)
public abstract class BlockableEventLoopMixin {

    /** See {@link ForeignMainWork#enterWait}. */
    @WrapMethod(method = "managedBlock(Ljava/util/function/BooleanSupplier;)V")
    private void fabrolia$workWhileModWaits(BooleanSupplier condition, Operation<Void> original) {
        Object wait = ForeignMainWork.enterWait();
        if (wait == null) {
            original.call(condition);
            return;
        }
        try {
            original.call(condition);
        } finally {
            ForeignMainWork.exit(wait);
        }
    }
}
