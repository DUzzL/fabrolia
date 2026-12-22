package com.axalotl.fabrolia.common.mixin.orderid;

import com.axalotl.fabrolia.common.regions.IslandRegistry;
import com.axalotl.fabrolia.common.regions.OrderIds;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = IslandRegistry.class, remap = false)
abstract class IslandTopologyOrderMixin {
    @Shadow @Final private Long2ObjectOpenHashMap<IslandRegistry.PIsland> islands;

    @Inject(method = "logEvent", at = @At("HEAD"), require = 1, allow = 1)
    private void fabrolia$orderTopology(long gameTime, String type, long survivor, long[] others,
                                         int cells, String reason, CallbackInfo ci) {
        // A restarted clock's identity takes over from the ones it replaces like the survivor of a merge.
        boolean merge = type.equals("MERGE") || type.equals("RESTART");
        if (!merge && !type.equals("SPLIT")) return;
        var predecessors = new IslandRegistry.PIsland[others.length];
        for (int i = 0; i < others.length; i++) predecessors[i] = islands.get(others[i]);
        OrderIds.topologyChanged(islands.get(survivor), predecessors, merge);
    }
}
