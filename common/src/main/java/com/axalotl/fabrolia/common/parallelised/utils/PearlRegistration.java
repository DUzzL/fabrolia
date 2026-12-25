package com.axalotl.fabrolia.common.parallelised.utils;

import net.minecraft.world.entity.Entity;

/**
 * Vanilla-matching pearl owner-registry and serialization rules (kept separate for direct unit testing).
 * {@code UNLOADED_WITH_PLAYER} stays registered (for {@code PlayerList.remove} iteration) but is not serialized.
 */
public final class PearlRegistration {

    private PearlRegistration() {}

    /** True iff vanilla {@code ThrownEnderpearl.onRemoval} would deregister the pearl. */
    public static boolean noLongerBelongsToOwner(Entity.RemovalReason reason) {
        return reason != null && reason != Entity.RemovalReason.UNLOADED_WITH_PLAYER;
    }

    /** True iff vanilla {@code saveEnderPearls} would serialize the pearl (only live, non-removed pearls). */
    public static boolean serializable(Entity.RemovalReason reason) {
        return reason == null;
    }
}
