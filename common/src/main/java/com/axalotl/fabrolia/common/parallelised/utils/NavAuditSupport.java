package com.axalotl.fabrolia.common.parallelised.utils;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Mob;

/**
 * Package bridge for the nav-leak sweep: section membership is authoritative because unloaded entities may keep {@code
 * isRemoved == false}.
 */
public final class NavAuditSupport {

    private NavAuditSupport() {}

    public static boolean gone(ServerLevel level, Mob mob) {
        if (mob == null || mob.isRemoved()) {
            return true;
        }
        if (mob.level() != level) {
            return true;
        }
        return !ParallelSpawnHelper.fabrolia$inSectionsTolerant(level, mob);
    }
}
