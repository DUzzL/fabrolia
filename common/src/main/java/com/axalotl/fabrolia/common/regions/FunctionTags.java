package com.axalotl.fabrolia.common.regions;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;

import java.util.HashSet;

/** An absence test, not an alternative source of selector results. The mutable set is owner-only. */
public final class FunctionTags extends HashSet<String> {
    public interface Access {
        /** A negative answer needs neither a read of the tag set nor a call to a foreign getter. */
        boolean fabrolia$mayMatch(EntityType<?> exact, long requiredTag);
    }

    private static final ClassValue<Boolean> ORDINARY = new ClassValue<>() {
        @Override protected Boolean computeValue(Class<?> type) {
            try {
                return type.getMethod("entityTags").getDeclaringClass() == Entity.class
                        && type.getMethod("getType").getDeclaringClass() == Entity.class;
            } catch (NoSuchMethodException impossible) {
                throw new AssertionError(impossible);
            }
        }
    };

    public static boolean ordinary(Class<?> type) {
        return ORDINARY.get(type);
    }

    private volatile long possible;

    public boolean mayContain(long requiredTag) {
        return requiredTag == 0 || (possible & requiredTag) != 0;
    }

    static long bit(String tag) {
        return 1L << tag.hashCode();
    }

    /** Includes load's addAll and direct set edits. Never clear a bit: collisions are harmless. */
    @Override public boolean add(String tag) {
        if (tag != null) possible |= bit(tag);
        return super.add(tag);
    }
}
