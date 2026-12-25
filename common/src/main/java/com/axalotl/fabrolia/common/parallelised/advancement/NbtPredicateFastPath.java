package com.axalotl.fabrolia.common.parallelised.advancement;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.NumericTag;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;

import java.util.Set;

/**
 * Direct-accessor fast path for {@code NbtPredicate#matches(Entity)} avoiding full
 * {@code saveWithoutId} serialization when the predicate only checks supported keys.
 * Returns {@code null} on any unsupported key so callers fall back to vanilla.
 */
public final class NbtPredicateFastPath {

    private NbtPredicateFastPath() {}

    public static Boolean tryMatch(Entity entity, CompoundTag expected) {
        if (expected == null || expected.isEmpty()) return Boolean.TRUE;

        Set<String> keys = expected.keySet();
        CompoundTag minimal = new CompoundTag();

        for (String key : keys) {
            if (!extractKey(entity, key, minimal)) {
                return null;
            }
        }

        return NbtUtils.compareNbt(expected, minimal, true);
    }

    private static boolean extractKey(Entity entity, String key, CompoundTag out) {
        switch (key) {
            case "TicksFrozen": {
                // Vanilla saveWithoutId omits TicksFrozen when 0; match that for subset comparison.
                int ticks = entity.getTicksFrozen();
                if (ticks > 0) out.putInt("TicksFrozen", ticks);
                return true;
            }
            case "ShoulderEntityLeft":
            case "ShoulderEntityRight": {
                if (!(entity instanceof Player player)) return false;
                boolean present = key.equals("ShoulderEntityLeft")
                        ? player.getShoulderParrotLeft().isPresent()
                        : player.getShoulderParrotRight().isPresent();
                if (!present) return true;
                // Shoulder slots only hold parrots; isHandled() restricts nested checks to {id}.
                CompoundTag perKey = new CompoundTag();
                perKey.putString("id", "minecraft:parrot");
                out.put(key, perKey);
                return true;
            }
            default:
                return false;
        }
    }

    /** Allocation-free eligibility pre-check; rejects nested shoulder keys beyond {@code id}. */
    public static boolean isHandled(CompoundTag expected) {
        if (expected == null || expected.isEmpty()) return true;
        for (String key : expected.keySet()) {
            switch (key) {
                case "TicksFrozen":
                    if (!(expected.get(key) instanceof NumericTag)) return false;
                    break;
                case "ShoulderEntityLeft":
                case "ShoulderEntityRight": {
                    CompoundTag inner = expected.getCompoundOrEmpty(key);
                    if (inner.isEmpty()) return false;
                    for (String innerKey : inner.keySet()) {
                        if (!"id".equals(innerKey)) return false;
                    }
                    break;
                }
                default:
                    return false;
            }
        }
        return true;
    }
}
