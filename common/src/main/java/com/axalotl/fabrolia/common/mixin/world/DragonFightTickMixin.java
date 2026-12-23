package com.axalotl.fabrolia.common.mixin.world;

import com.axalotl.fabrolia.common.regions.DragonCrystalRouting;
import com.axalotl.fabrolia.common.regions.IslandCommands;
import com.axalotl.fabrolia.common.regions.IslandRegistry;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.RegionizedServer;
import com.axalotl.fabrolia.common.regions.FailStops;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.dimension.end.DragonRespawnStage;
import net.minecraft.world.level.dimension.end.EnderDragonFight;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import java.util.List;

/** Production audit — same class as RaidTickMixin: the dragon fight ticks on
 *  MAIN and mutates the dragon/crystals/portal owned by the End's central
 *  island. Claim that island for the fight tick (W cadence for the fight
 *  island — vanilla semantics; the rest of the End stays independent). */
@Mixin(EnderDragonFight.class)
public abstract class DragonFightTickMixin {

    @Shadow @Final private ServerLevel level;
    @Shadow private boolean dragonKilled;
    @Shadow private @Nullable BlockPos exitPortalLocation;
    @Shadow private @Nullable DragonRespawnStage respawnStage;

    @WrapMethod(method = "tick")
    private void fabrolia$ownerSafeFightTick(Operation<Void> original) {
        RegionizedServer rs = RegionScheduler.forLevel(this.level);
        if (rs == null || !rs.asyncActive || rs.currentThreadHoldsAllClaims()) {
            RegionScheduler.runSuccessBodyIfHealthy(() -> original.call());
            return;
        }
        IslandRegistry.PIsland owner = rs.islandOwnerOfChunk(ChunkPos.pack(0, 0));
        if (owner == null) {
            RegionScheduler.runSuccessBodyIfHealthy(() -> original.call());
            return;
        }
        IslandCommands.mainClaim(owner);
        Throwable failure = null;
        try {
            RegionScheduler.runSuccessBodyIfHealthy(() -> original.call());
        } catch (Throwable bodyFailure) {
            failure = RegionScheduler.publishFatalAndSelectWinner(bodyFailure);
        }
        try {
            IslandCommands.mainRelease(owner);
        } catch (Throwable cleanupFailure) {
            failure = RegionScheduler.publishFatalAndSelectWinner(
                    FailStops.mergeFailure(failure, cleanupFailure));
        }
        if (failure == null) {
            try {
                // Claim release is mandatory cleanup, not a success edge.
                // Linearize the normal return against a peer generation W.
                RegionScheduler.commitSuccessIfHealthy(() -> {});
            } catch (Throwable peerFailure) {
                failure = RegionScheduler.publishFatalAndSelectWinner(peerFailure);
            }
        }
        if (failure != null) {
            IslandCommands.publishAndPropagate(failure);
        }
    }

    /** A crystal destroyed outside the central island: see DragonCrystalRouting (audit D-13). */
    @WrapMethod(method = "onCrystalDestroyed")
    private void fabrolia$crystalOnCentralOwner(EndCrystal crystal,
                                                net.minecraft.world.damagesource.DamageSource source,
                                                Operation<Void> original) {
        DragonCrystalRouting.onCrystalDestroyed(this.level, () -> original.call(crystal, source));
    }

    /**
     * Vanilla looks for the crystals of the exit portal after each crystal that is placed anywhere in
     * The End. Only the respawn itself changes the central island, so only that waits for its claim.
     */
    @WrapMethod(method = "respawnDragon")
    private void fabrolia$respawnOnCentralOwner(List<EndCrystal> crystals, Operation<Void> original) {
        if (!DragonCrystalRouting.deferRespawn(this.level, (EnderDragonFight) (Object) this)) {
            original.call(crystals);
        }
    }

    /** A fight without a known exit portal (an old world) searches it first, and may build one. */
    @WrapMethod(method = "tryRespawn")
    private void fabrolia$findPortalOnCentralOwner(Operation<Void> original) {
        if (this.exitPortalLocation == null && this.dragonKilled && this.respawnStage == null
                && DragonCrystalRouting.deferRespawn(this.level, (EnderDragonFight) (Object) this)) {
            return;
        }
        original.call();
    }
}
