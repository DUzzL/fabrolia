package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.mixin.entity.CreeperExplosionAccessor;
import com.axalotl.fabrolia.common.mixin.entity.LargeFireballExplosionAccessor;
import com.axalotl.fabrolia.common.mixin.entity.MinecartTntExplosionAccessor;
import com.axalotl.fabrolia.common.mixin.entity.PrimedTntExplosionAccessor;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.projectile.hurtingprojectile.LargeFireball;
import net.minecraft.world.entity.vehicle.minecart.MinecartTNT;
import net.minecraft.world.phys.Vec3;

/** Whole-tick admission for TNT whose blast can leave its exclusive island, and for a mod's explosion. */
public final class TntExplosionFootprint {
    private TntExplosionFootprint() {}

    static boolean requiresGlobalFence(RegionizedServer runtime, Region region, PrimedTnt tnt) {
        if (tnt.getFuse() > 1 || region.domain == null || region.domain.owner == null) return false;
        // handlePortal precedes movement and explosion in Vanilla. A possible
        // transfer cannot be certified from the current spatial footprint.
        if (tnt.portalProcess != null) return true;
        Vec3 motion = tnt.getDeltaMovement();
        float power = ((PrimedTntExplosionAccessor) tnt).fabrolia$explosionPower();
        return !ownsFootprint(runtime, region.domain.owner,
                tnt.getX(), tnt.getZ(), motion.x, motion.z, power);
    }

    /**
     * Checks non-root TNT and other self-exploding entities (cart, swelling creeper, fireball) across the passenger
     * tree.
     */
    // NBT or commands can raise their power past the halo; vanilla strengths from a core cell never leave the island.
    static boolean explosiveTreeLeavesIsland(RegionizedServer runtime, Region region, Entity root) {
        if (region.domain == null || region.domain.owner == null) return false;
        return treeLeavesIsland(runtime, region.domain.owner, root, true);
    }

    /** Passenger subtree variant: includes root {@link PrimedTnt} since it skipped root admission. */
    static boolean explosiveTreeLeavesIsland(RegionizedServer runtime, IslandRegistry.PIsland owner, Entity entity) {
        return owner != null && treeLeavesIsland(runtime, owner, entity, false);
    }

    private static boolean treeLeavesIsland(RegionizedServer runtime, IslandRegistry.PIsland owner,
                                            Entity entity, boolean root) {
        if (!(root && entity instanceof PrimedTnt) && leavesIsland(runtime, owner, entity)) return true;
        for (Entity passenger : entity.getPassengers()) {
            if (treeLeavesIsland(runtime, owner, passenger, false)) return true;
        }
        return false;
    }

    private static boolean leavesIsland(RegionizedServer runtime, IslandRegistry.PIsland owner, Entity entity) {
        float power;
        if (entity instanceof PrimedTnt tnt) {
            if (tnt.getFuse() > 1) return false;
            if (tnt.portalProcess != null) return true;
            power = ((PrimedTntExplosionAccessor) tnt).fabrolia$explosionPower();
        } else if (entity instanceof MinecartTNT cart) {
            MinecartTntExplosionAccessor explosion = (MinecartTntExplosionAccessor) cart;
            power = explosion.fabrolia$explosionPowerBase() + explosion.fabrolia$explosionSpeedFactor() * 7.5F;
        } else if (entity instanceof Creeper creeper) {
            if (!creeper.isIgnited() && creeper.getSwellDir() <= 0) return false;
            power = ((CreeperExplosionAccessor) creeper).fabrolia$explosionRadius() * (creeper.isPowered() ? 2.0F : 1.0F);
        } else if (entity instanceof LargeFireball fireball) {
            power = ((LargeFireballExplosionAccessor) fireball).fabrolia$explosionPower();
        } else {
            return false;
        }
        Vec3 motion = entity.getDeltaMovement();
        return !ownsFootprint(runtime, owner, entity.getX(), entity.getZ(), motion.x, motion.z, power);
    }

    public static boolean leavesRunningIsland(ServerLevel level, double x, double z, float radius) {
        if (!IslandMainCall.inIslandTick()) return false;
        IslandRegistry.PIsland island = IslandMainCall.runningIsland();
        return island != null && (island.domainLevel() != level
                || !ownsFootprint(RegionScheduler.forLevel(level), island, x, z, 0, 0, radius));
    }

    /** Power is clamped to 0..128; reach {@code 2r + 4} covers entity queries, rays, and pre-blast movement. */
    static boolean ownsFootprint(RegionizedServer runtime, IslandRegistry.PIsland owner,
                                 double x, double z, double vx, double vz, float power) {
        if (owner == null || owner.retired || !Double.isFinite(x) || !Double.isFinite(z)
                || !Double.isFinite(vx) || !Double.isFinite(vz)
                || !Float.isFinite(power) || power < 0 || power > 128) return false;
        double reach = power * 2.0 + 4.0;
        double minX = x - Math.abs(vx) - reach;
        double maxX = x + Math.abs(vx) + reach;
        double minZ = z - Math.abs(vz) - reach;
        double maxZ = z + Math.abs(vz) + reach;
        if (minX < -30_000_000 || maxX > 30_000_000
                || minZ < -30_000_000 || maxZ > 30_000_000) return false;
        int blockShift = runtime.regionizer().grid.shift + 4;
        int minCellX = ((int) Math.floor(minX)) >> blockShift;
        int maxCellX = ((int) Math.floor(maxX)) >> blockShift;
        int minCellZ = ((int) Math.floor(minZ)) >> blockShift;
        int maxCellZ = ((int) Math.floor(maxZ)) >> blockShift;
        // Huge modded velocities are routed before scanning a massive area.
        if (((long) maxCellX - minCellX + 1) * ((long) maxCellZ - minCellZ + 1) > 4096) return false;
        for (int cellX = minCellX; cellX <= maxCellX; cellX++) {
            for (int cellZ = minCellZ; cellZ <= maxCellZ; cellZ++) {
                long key = (cellX & 0xFFFFFFFFL) | ((cellZ & 0xFFFFFFFFL) << 32);
                if (runtime.islandOwnerOfCell(key) != owner) return false;
            }
        }
        return true;
    }
}
