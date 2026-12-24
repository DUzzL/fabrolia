package com.axalotl.fabrolia.common.regions.crowd;

import com.axalotl.fabrolia.api.fastutil.Int2ObjectConcurrentHashMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import java.util.function.ToLongFunction;
import net.minecraft.core.Holder;
import net.minecraft.core.TypedInstance;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntityTypeTest;

/** Negative type hints only. Selector predicates, limits and callbacks always see live values. */
public final class EntityTypePages {
    private static final ToLongFunction<EntityAccess> TYPES = EntityTypePages::mask;
    private static final ClassValue<Boolean> DIRECT_TYPE = new ClassValue<>() {
        @Override protected Boolean computeValue(Class<?> type) {
            if (!type.getName().startsWith("net.minecraft.")) return false;
            try {
                return type.getMethod("getType").getDeclaringClass() == Entity.class
                        && type.getMethod("typeHolder").getDeclaringClass() == Entity.class
                        && type.getMethod("is", TagKey.class).getDeclaringClass() == TypedInstance.class;
            } catch (ReflectiveOperationException | LinkageError | SecurityException unavailable) {
                return false;
            }
        }
    };

    private EntityTypePages() {}

    /** {@code test}, for a scan whose matches all carry a type in {@code tag}. */
    public record TaggedTypes<T extends Entity>(EntityTypeTest<Entity, T> test, TagKey<EntityType<?>> tag)
            implements EntityTypeTest<Entity, T> {
        @Override public T tryCast(Entity entity) {
            return test.tryCast(entity);
        }

        @Override public Class<? extends Entity> getBaseClass() {
            return test.getBaseClass();
        }
    }

    public static <T extends EntityAccess> Int2ObjectMap<T> newLookup() {
        return Int2ObjectConcurrentHashMap.withClassifiedSnapshots(TYPES);
    }

    private static long mask(EntityAccess value) {
        if (!(value instanceof Entity entity) || !DIRECT_TYPE.get(entity.getClass())) return -1L;
        return 1L << System.identityHashCode(entity.getType());
    }

    public static <T extends EntityAccess> ObjectIterator<T> candidates(Int2ObjectMap<T> ids, EntityTypeTest<?, ?> test) {
        if (CrowdSpatialTransform.typePagesSupported() && ids instanceof Int2ObjectConcurrentHashMap<T> pages
                && pages.size() >= 1024) {
            // Hash collisions can keep a page, never hide a match.
            if (test instanceof EntityType<?> type && type.getClass() == EntityType.class) {
                return pages.candidates(TYPES, 1L << System.identityHashCode(type));
            }
            if (test instanceof TaggedTypes<?> tagged && CrowdSpatialTransform.nativeTypeHolder()) {
                return pages.candidates(TYPES, mask(tagged.tag()));
            }
        }
        return ids.values().iterator();
    }

    private static long mask(TagKey<EntityType<?>> tag) {
        long mask = 0;
        for (Holder<EntityType<?>> type : BuiltInRegistries.ENTITY_TYPE.getTagOrEmpty(tag)) {
            mask |= 1L << System.identityHashCode(type.value());
        }
        return mask;
    }
}
