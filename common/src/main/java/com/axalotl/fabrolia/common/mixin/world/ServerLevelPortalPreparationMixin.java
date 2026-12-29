package com.axalotl.fabrolia.common.mixin.world;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.regions.NetherPortalPreparation;
import com.axalotl.fabrolia.common.regions.PoiChangeOrder;
import com.axalotl.fabrolia.common.regions.PoiPublicationFence;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.TickTask;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.ProgressListener;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import net.minecraft.world.entity.ai.village.poi.PoiTypes;
import net.minecraft.world.level.border.WorldBorder;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.function.Consumer;

@Mixin(ServerLevel.class)
public abstract class ServerLevelPortalPreparationMixin implements NetherPortalPreparation.PoiAccess {
    @Unique
    private final PoiPublicationFence fabrolia$portalPublications =
            new PoiPublicationFence(RegionScheduler::publishFatalAndSelectWinner);

    @Unique
    private final PoiChangeOrder fabrolia$poiChanges = new PoiChangeOrder();

    @Override
    public PoiPublicationFence fabrolia$portalPublications() {
        return this.fabrolia$portalPublications;
    }

    /**
     * Only {@code nether_portal} POI changes enter the portal publication fence.
     * Non-portal POIs publish inline on simulation threads (matching vanilla's
     * ticking-thread {@code server.execute}) so same-tick villager/raid lookups see them.
     */
    @WrapOperation(method = {"lambda$updatePOIOnBlockStateChange$0", "lambda$updatePOIOnBlockStateChange$2"},
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/MinecraftServer;execute(Ljava/lang/Runnable;)V"),
            require = 2, allow = 2)
    private void fabrolia$trackPortalPublication(MinecraftServer server, Runnable callback,
                                                Operation<Void> original,
                                                @Local(argsOnly = true) BlockPos pos,
                                                @Local(argsOnly = true) Holder<PoiType> poiType) {
        long position = pos.asLong();
        Consumer<Runnable> execute = change -> original.call(server, change);
        Consumer<Runnable> queue = change -> server.schedule(new TickTask(server.getTickCount(), change));
        if (!poiType.is(PoiTypes.NETHER_PORTAL)) {
            this.fabrolia$poiChanges.publish(position, callback, ParallelProcessor.isServerExecutionThread(), execute, queue);
            return;
        }
        // execute may run at once on Main although adds of the world generation still wait there.
        // A replaced portal block must not be removed before it was added.
        boolean generating = NetherPortalPreparation.deferGenerationPublication((ServerLevel) (Object) this);
        this.fabrolia$portalPublications.submit(callback,
                tracked -> this.fabrolia$poiChanges.publish(position, tracked, false, generating ? queue : execute, queue));
    }

    @Inject(method = "save", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerChunkCache;save(Z)V"), require = 1, allow = 1)
    private void fabrolia$publishPoiBeforeSavingChunks(ProgressListener listener, boolean flush,
                                                       boolean skipSave, CallbackInfo ci) {
        this.fabrolia$poiChanges.drainForSave();
    }

    @Inject(method = "getWorldBorder", at = @At("HEAD"), cancellable = true)
    private void fabrolia$fixedPortalBorder(CallbackInfoReturnable<WorldBorder> cir) {
        WorldBorder border = NetherPortalPreparation.snapshotBorder((ServerLevel) (Object) this);
        if (border != null) cir.setReturnValue(border);
    }
}
