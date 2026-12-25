package com.axalotl.fabrolia.common.mixin.crowd;

import com.axalotl.fabrolia.api.utils.ConcurrentList;
import com.axalotl.fabrolia.common.regions.crowd.CrowdSectionMoves;
import com.axalotl.fabrolia.common.regions.crowd.CrowdSpatial;
import java.util.List;
import java.util.Map;
import net.minecraft.util.ClassInstanceMultiMap;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(ClassInstanceMultiMap.class)
abstract class CrowdSpatialStorageMixin implements CrowdSpatial.Storage, CrowdSectionMoves.Buckets {
    @Shadow @Final private List<?> allInstances;
    @Shadow @Final private Map<Class<?>, List<?>> byClass;

    @Override
    public Iterable<? extends List<?>> fabrolia$buckets() {
        return byClass.values();
    }

    @Override
    public ConcurrentList<?> fabrolia$crowdSnapshotSource() {
        return allInstances instanceof ConcurrentList<?> list ? list : null;
    }

    @Override
    public ConcurrentList<?> fabrolia$crowdSnapshotSource(Class<?> type) {
        return byClass.get(type) instanceof ConcurrentList<?> list ? list : null;
    }
}
