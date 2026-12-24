package com.axalotl.fabrolia.common.regions.crowd;

import com.axalotl.fabrolia.common.mixin.entity.CreeperExplosionAccessor;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.creaking.Creaking;
import net.minecraft.world.entity.monster.cubemob.SulfurCube;
import net.minecraft.world.entity.monster.piglin.Piglin;
import net.minecraft.world.entity.monster.warden.Warden;
import net.minecraft.world.entity.raid.Raider;

public final class CrowdCombat {
    private CrowdCombat() {}

    public static boolean needsStop() {
        return CrowdPhase.active() && !CrowdPhase.inExclusive();
    }

    /** Checked at admission and again before starting the live entity body. */
    public static boolean requiresOwner(Mob mob) {
        // A warden's vibration listener, anger and sonic attack share live targets beyond contact range.
        if (mob instanceof Warden) return true;
        // The existing explosive admission runs outside a crowd; a stop by itself cannot claim a neighboring island.
        if (mob instanceof Creeper creeper) return needsBlastOwner(creeper);
        if (mob instanceof SulfurCube cube) return cube.isPrimed() || cube.canExplode() || cube.hasBodyItem();
        // A bound Creaking holds a two-way relationship with a ticking block entity.
        if (mob instanceof Creaking creaking) return creaking.isHeartBound();
        // A baby can choose and join a live hoglin/piglin rider tree in the same tick.
        if (mob instanceof Piglin piglin) return piglin.isBaby();
        // Raid goals can use the leader/banner/item and wave state in the same tick as joining.
        return mob instanceof Raider raider && (raider.getCurrentRaid() != null
                || raider.canJoinRaid() && raider.level() instanceof ServerLevel level
                && level.getGameTime() % 20L == 0L && level.getRaidAt(raider.blockPosition()) != null);
    }

    public static boolean needsBlastOwner(Creeper creeper) {
        int direction = creeper.getSwellDir();
        CreeperExplosionAccessor fuse = (CreeperExplosionAccessor) creeper;
        // Vanilla clamps negative progress to zero before comparing it with a possibly zero NBT fuse.
        return creeper.isIgnited() || direction > 0
                || Math.max(0, fuse.fabrolia$swell() + direction) >= fuse.fabrolia$maxSwell();
    }
}
