package com.axalotl.fabrolia.common.regions;

/**
 * Explicit clock-domain tag carried by every {@code LevelChunkTicks} container.
 *
 * <p>Every trigger time in a container is expressed in its tagged clock domain: {@link #WALL}
 * (real {@code gameTime}, id = -1) or an island's logical clock (id/gen). Domain transitions
 * rebase triggers and retag atomically ({@link TickDomains#rebaseTo}); consumers always resolve
 * the tag rather than guessing from ownership. Vanilla-constructed containers default to {@link #WALL}.
 */
public interface FabroliaTickDomain {

    long WALL = -1;

    long fabrolia$domainIsland();

    long fabrolia$domainGen();

    void fabrolia$setDomain(long islandId, long gen);
}
