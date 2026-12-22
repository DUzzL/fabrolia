package com.axalotl.fabrolia.common.mixin.alternatecurrent;

import alternate.current.interfaces.mixin.IServerLevel;
import alternate.current.wire.Config;
import alternate.current.wire.WireHandler;
import com.axalotl.fabrolia.common.regions.PerThreadWireHandlers;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.redstone.Orientation;
import net.minecraft.world.level.storage.LevelStorageSource.LevelStorageAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Alternate Current 1.9.0 keeps one {@code WireHandler} per level: its node map, search and
 * update queues, node cache and {@code updating} flag belong to the cascade in progress.
 * Islands of one level run cascades at once, so on the shared handler one island's update
 * joined or cleared another's queue. Each thread drives its own unmodified handler instead,
 * as {@code FabroliaThreadNeighborUpdaters} does for vanilla's updater; a nested update stays
 * on its thread and joins the running cascade as upstream intends.
 *
 * <p>The level keeps handing out its own handler, so the command and the save hook still use
 * the one real config. A per-thread handler is built with a null storage, which upstream never
 * passes, and gets upstream's {@code Config.Derived} view of that config: reads delegate,
 * {@code load} and {@code save} do nothing, so a worker's first update cannot reload the file
 * over an unsaved {@code /alternatecurrent} change.
 *
 * <p>This isolates cascade state, not the ownership of the chunks being updated.
 */
@Pseudo
@Mixin(targets = "alternate.current.wire.WireHandler", remap = false)
public abstract class AlternateCurrentWireHandlerMixin {

    /** Null on a per-thread handler, which always runs its own calls. */
    @Unique
    private PerThreadWireHandlers<WireHandler> fabrolia$threadHandlers;

    @WrapOperation(method = "<init>",
            at = @At(value = "INVOKE",
                    target = "Lalternate/current/wire/Config;forLevel("
                            + "Lnet/minecraft/server/level/ServerLevel;"
                            + "Lnet/minecraft/world/level/storage/LevelStorageSource$LevelStorageAccess;)"
                            + "Lalternate/current/wire/Config;",
                    remap = false),
            require = 1, allow = 1, remap = false)
    private Config fabrolia$shareLevelConfig(ServerLevel level, LevelStorageAccess storage,
                                             Operation<Config> original) {
        if (storage != null) return original.call(level, storage);
        return new Config.Derived(((IServerLevel) level).alternate_current$getWireHandler().getConfig());
    }

    @Inject(method = "<init>", at = @At("TAIL"), require = 1, allow = 1, remap = false)
    private void fabrolia$ownThreadHandlers(ServerLevel level, LevelStorageAccess storage, CallbackInfo ci) {
        if (storage != null) {
            this.fabrolia$threadHandlers = new PerThreadWireHandlers<>(
                    (WireHandler) (Object) this, () -> new WireHandler(level, null));
        }
    }

    @Unique
    private WireHandler fabrolia$threadHandler() {
        PerThreadWireHandlers<WireHandler> handlers = this.fabrolia$threadHandlers;
        return handlers == null ? (WireHandler) (Object) this : handlers.current();
    }

    @WrapMethod(method = "onWireUpdated", require = 1, allow = 1, remap = false)
    private boolean fabrolia$updateOnThreadHandler(BlockPos pos, BlockState state, Orientation orientation,
                                                   Operation<Boolean> original) {
        WireHandler handler = fabrolia$threadHandler();
        return handler == (Object) this
                ? original.call(pos, state, orientation)
                : handler.onWireUpdated(pos, state, orientation);
    }

    @WrapMethod(method = "onWireAdded", require = 1, allow = 1, remap = false)
    private void fabrolia$addOnThreadHandler(BlockPos pos, BlockState state, Operation<Void> original) {
        WireHandler handler = fabrolia$threadHandler();
        if (handler == (Object) this) {
            original.call(pos, state);
        } else {
            handler.onWireAdded(pos, state);
        }
    }

    @WrapMethod(method = "onWireRemoved", require = 1, allow = 1, remap = false)
    private void fabrolia$removeOnThreadHandler(BlockPos pos, BlockState state, Operation<Void> original) {
        WireHandler handler = fabrolia$threadHandler();
        if (handler == (Object) this) {
            original.call(pos, state);
        } else {
            handler.onWireRemoved(pos, state);
        }
    }
}
