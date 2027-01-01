package com.axalotl.fabrolia.common.parallelised.utils;

import net.minecraft.core.TypedInstance;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.entity.EntityTypeTest;

import java.util.function.Predicate;

/** Retain the tag key, not its contents: compiled selectors can survive a tag reload. */
public record SelectorTypeTag(TagKey<EntityType<?>> key, Predicate<Entity> predicate)
        implements Predicate<Entity>, EntityTypeTest<Entity, Entity> {
    @Override public boolean test(Entity entity) { return predicate.test(entity); }
    @Override public Entity tryCast(Entity entity) { return entity; }
    @Override public Class<Entity> getBaseClass() { return Entity.class; }

    /** Added to a lookup whose iteration was changed, or an entity with a patched type getter. */
    public interface FullWalk {}

    private static final ClassValue<Boolean> FIXED_TYPE = new ClassValue<>() {
        @Override protected Boolean computeValue(Class<?> type) {
            try {
                return type.getMethod("getType").getDeclaringClass() == Entity.class
                        && type.getMethod("typeHolder").getDeclaringClass() == Entity.class
                        && type.getMethod("is", TagKey.class).getDeclaringClass() == TypedInstance.class;
            } catch (NoSuchMethodException e) {
                throw new AssertionError(e);
            }
        }
    };

    public static EntityType<?> stableType(Object value) {
        return value instanceof Entity entity && !(value instanceof FullWalk) && FIXED_TYPE.get(value.getClass())
                ? entity.getType() : null;
    }
}
