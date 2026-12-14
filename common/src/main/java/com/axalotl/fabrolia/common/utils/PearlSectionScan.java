package com.axalotl.fabrolia.common.utils;

import net.minecraft.world.level.entity.EntitySection;

import java.util.function.Predicate;

/**
 * Read-only section walk for {@link PearlTrace}: the same sections and entities as
 * {@code getExistingSectionsInChunk(chunk).toList()} plus {@code getEntities()}, without the
 * stream, the list copy and the per-section lambda on every chunk demotion.
 */
public final class PearlSectionScan {

    private PearlSectionScan() {}

    /** Implemented by {@code EntitySectionStorageMixin}. */
    public interface Storage {
        /** Tests every existing section of the chunk (HIDDEN ones included) in section order and
         *  stops at the first match; vanilla's {@code getChunkSections} range. */
        boolean fabrolia$anySectionInChunk(long packedChunkPos, Predicate<EntitySection<?>> test);
    }

    /** Implemented by {@code EntitySectionAddIndexMixin}. */
    public interface Section {
        /** The section's entity collection, iterated read-only. */
        Iterable<?> fabrolia$entities();
    }
}
