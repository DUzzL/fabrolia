package com.axalotl.fabrolia.common.parallelised.utils;

import com.axalotl.fabrolia.common.regions.PearlLandings;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownEnderpearl;

import java.util.Set;

/**
 * Volatile successor link and logout handoff state for a replaced {@link ServerPlayer},
 * letting pearl ticks distinguish session replacement from owner death without touching PlayerList.
 */
public interface PearlOwnerSessionAccess {

    ServerPlayer fabrolia$pearlSessionSuccessor();

    void fabrolia$publishPearlSessionSuccessor(ServerPlayer successor, boolean liveHandoff);

    boolean fabrolia$pearlSessionReplacementWasLive();

    boolean fabrolia$beginPlayerListRemoval();

    void fabrolia$finishPlayerListRemoval(boolean completed);

    PearlLandings fabrolia$pearlLandings();

    boolean fabrolia$pearlHandoffSaveConsumed();

    boolean fabrolia$tryConsumePearlHandoffSave();

    void fabrolia$publishPearlLogoutSnapshot(Set<ThrownEnderpearl> savedPearls);

    Set<ThrownEnderpearl> fabrolia$pearlLogoutSnapshot();
}
