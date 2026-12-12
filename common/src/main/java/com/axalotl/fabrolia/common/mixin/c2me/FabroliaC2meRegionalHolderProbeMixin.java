package com.axalotl.fabrolia.common.mixin.c2me;

import com.axalotl.fabrolia.common.regions.C2meHolderProbe;
import com.axalotl.fabrolia.common.regions.RegionalHolderLookup;
import com.axalotl.fabrolia.common.utils.C2meRegionalHolderCompatibility;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import it.unimi.dsi.fastutil.objects.Object2ReferenceOpenHashMap;
import net.minecraft.world.level.ChunkPos;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.concurrent.locks.StampedLock;

@Pseudo
@Mixin(targets = C2meRegionalHolderCompatibility.SCHEDULER, remap = false)
public abstract class FabroliaC2meRegionalHolderProbeMixin implements C2meHolderProbe.Access {
    @Shadow @Final private Object2ReferenceOpenHashMap<?, ?> items;
    @Shadow @Final private StampedLock itemsLock;

    @Unique private C2meHolderProbe fabrolia$regionalHolderProbe;

    // Both constructor paths initialize the map here. C2ME calls this overload directly.
    @Inject(method = "<init>(Lcom/ishland/flowsched/scheduler/ObjectFactory;)V",
            at = @At("RETURN"), require = 0, allow = 1, remap = false)
    private void fabrolia$installRegionalHolderProbe(CallbackInfo ci) {
        Class<?> tableType = items.getClass();
        if (getClass().getName().equals(C2meRegionalHolderCompatibility.CHUNK_SYSTEM)
                && tableType.getName().equals(C2meRegionalHolderCompatibility.TABLE)
                && tableType.getClassLoader() == getClass().getClassLoader()
                && tableType.getSuperclass() == Object2ReferenceOpenHashMap.class) {
            fabrolia$regionalHolderProbe = new C2meHolderProbe(items, itemsLock, tableType);
        }
    }

    @Override
    public @Nullable RegionalHolderLookup.Source fabrolia$boundRegionalHolderSource() {
        C2meHolderProbe source = fabrolia$regionalHolderProbe;
        return source != null && source.isBound() ? source : null;
    }

    // Keep FlowSched's optimistic-read envelope AND the subsequent holder
    // monitor/readiness probes. Never intercept the read-lock fallback get.
    @WrapOperation(method = "getHolder(Ljava/lang/Object;)Lcom/ishland/flowsched/scheduler/ItemHolder;",
            at = @At(value = "INVOKE", ordinal = 0,
                    target = "Lit/unimi/dsi/fastutil/objects/Object2ReferenceOpenHashMap;get(Ljava/lang/Object;)Ljava/lang/Object;"),
            require = 0, allow = 1, remap = false)
    private Object fabrolia$useRegionalHolderProbe(Object2ReferenceOpenHashMap<?, ?> table, Object key,
                                                  Operation<Object> original) {
        C2meHolderProbe source = fabrolia$regionalHolderProbe;
        if (source != null && table == items && key instanceof ChunkPos pos) {
            source.bind();
            RegionalHolderLookup batch = RegionalHolderLookup.current();
            if (batch != null && source.validates(batch, table, pos)) return batch.answer();
        }
        return original.call(table, key);
    }
}
