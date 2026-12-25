package com.axalotl.fabrolia.common.parallelised.utils;

import net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownEnderpearl;

import java.util.UUID;
import java.util.function.Consumer;

/** Hidden-inclusive pearl UUID index owned by one PersistentEntitySectionManager. */
public interface LoadedPearlIndexAccess {

    ThrownEnderpearl fabrolia$loadedPearl(UUID uuid);

    /** Visit every resident pearl (including HIDDEN sections) under the logout fence. */
    void fabrolia$forEachResidentPearl(Consumer<ThrownEnderpearl> action);

    /** Conservative hidden-inclusive fallback for the zero-age ticket guard. */
    boolean fabrolia$hasLoadedPearlInChunk(long packedChunkPos);

    void fabrolia$indexLoadedPearl(ThrownEnderpearl pearl);

    void fabrolia$unindexLoadedPearl(ThrownEnderpearl pearl);
}
