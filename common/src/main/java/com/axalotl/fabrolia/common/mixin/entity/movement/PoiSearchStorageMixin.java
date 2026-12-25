package com.axalotl.fabrolia.common.mixin.entity.movement;

import com.axalotl.fabrolia.common.utils.PoiSearch;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.chunk.storage.SectionStorage;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import java.util.Optional;

/** What {@link PoiSearch} needs of the section store; getOrLoad keeps every wrapper on it. */
@Mixin(SectionStorage.class)
public abstract class PoiSearchStorageMixin<R> implements PoiSearch.Storage {
    @Shadow
    protected abstract Optional<R> getOrLoad(long sectionKey);

    @Shadow
    @Final
    protected LevelHeightAccessor levelHeightAccessor;

    @Override
    public Optional<?> fabrolia$getOrLoad(long sectionKey) {
        return getOrLoad(sectionKey);
    }

    @Override
    public LevelHeightAccessor fabrolia$heights() {
        return levelHeightAccessor;
    }
}
