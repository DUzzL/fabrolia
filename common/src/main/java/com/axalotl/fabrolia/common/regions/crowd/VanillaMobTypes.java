package com.axalotl.fabrolia.common.regions.crowd;

import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.util.IdentityHashMap;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Mob;

/** Bound lazily on the first mob visit, after entity registration. No factories or world access. */
final class VanillaMobTypes {
    private static final IdentityHashMap<EntityType<?>, Class<?>> CLASSES = bindTypes();

    private VanillaMobTypes() {}

    static boolean matches(Mob mob) {
        return CLASSES.get(mob.getType()) == mob.getClass();
    }

    // A namespace test alone would admit a modded subclass using a vanilla type. A class
    // test alone would admit a vanilla factory reused under a mod's registration.
    private static IdentityHashMap<EntityType<?>, Class<?>> bindTypes() {
        var classes = new IdentityHashMap<EntityType<?>, Class<?>>();
        for (var field : EntityTypes.class.getDeclaredFields()) {
            int modifiers = field.getModifiers();
            if (field.getType() != EntityType.class || !Modifier.isPublic(modifiers)
                    || !Modifier.isStatic(modifiers) || !Modifier.isFinal(modifiers)
                    || !(field.getGenericType() instanceof ParameterizedType signature)
                    || !(signature.getActualTypeArguments()[0] instanceof Class<?> type)
                    || !Mob.class.isAssignableFrom(type) || !type.getName().startsWith("net.minecraft.world.entity.")) continue;
            try {
                EntityType<?> registration = (EntityType<?>) field.get(null);
                if ("minecraft".equals(EntityType.getKey(registration).getNamespace())) classes.put(registration, type);
            } catch (IllegalAccessException inaccessible) {
                throw new IllegalStateException("Cannot read public entity type " + field, inaccessible);
            }
        }
        return classes;
    }
}
