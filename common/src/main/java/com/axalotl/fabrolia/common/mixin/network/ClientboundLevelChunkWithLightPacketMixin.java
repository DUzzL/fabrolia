package com.axalotl.fabrolia.common.mixin.network;

import com.axalotl.fabrolia.common.regions.IslandCommands;
import com.axalotl.fabrolia.common.regions.IslandRegistry;
import com.axalotl.fabrolia.common.regions.OwnerBusyException;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.RegionizedServer;
import com.axalotl.fabrolia.common.regions.RegionalPlayerEntityTicksV2;
import com.axalotl.fabrolia.common.utils.FabroliaPalettedContainerLock;
import com.axalotl.fabrolia.common.regions.FailStops;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Builds {@code ClientboundLevelChunkPacketData} under the owner island's claim so
 * section data, block-entity map, and heightmaps form a coherent snapshot without racing
 * island-unit mutations. Main acquires via {@code mainClaimScoped}; pool threads spin up
 * to 200µs and throw {@link OwnerBusyException} so the caller falls back to Main. Section
 * read-locks remain for sync mode and unowned gap cells. Static because the record's
 * delegating constructor evaluates arguments before {@code this} exists.
 */
@Mixin(ClientboundLevelChunkWithLightPacket.class)
public abstract class ClientboundLevelChunkWithLightPacketMixin {

    @WrapOperation(
            method = "<init>(Lnet/minecraft/world/level/chunk/LevelChunk;Lnet/minecraft/world/level/lighting/LevelLightEngine;Ljava/util/BitSet;Ljava/util/BitSet;)V",
            at = @At(value = "NEW", target = "(Lnet/minecraft/world/level/chunk/LevelChunk;)Lnet/minecraft/network/protocol/game/ClientboundLevelChunkPacketData;")
    )
    private static ClientboundLevelChunkPacketData fabrolia$stableChunkData(
            LevelChunk chunk, Operation<ClientboundLevelChunkPacketData> original) {
        IslandRegistry.PIsland owner = null;
        boolean mainClaimed = false;
        boolean poolClaimed = false;
        ClientboundLevelChunkPacketData[] result = null;
        Throwable failure = null;
        try {
            if (chunk.getLevel() instanceof ServerLevel sl) {
                RegionizedServer rs = RegionScheduler.forLevel(sl);
                if (rs != null && rs.asyncActive && !rs.currentThreadHoldsAllClaims()) {
                    owner = rs.islandOwnerOfChunk(chunk.getPos().pack());
                    if (owner != null && RegionScheduler.isOwningCoordinator(owner)) {
                        // Owning unit itself is building: already exclusive.
                        owner = null;
                    }
                    if (owner != null) {
                        MinecraftServer srv = sl.getServer();
                        if (srv != null && RegionalPlayerEntityTicksV2.isPhysicalServerThread(srv)) {
                            mainClaimed = IslandCommands.mainClaimScoped(owner);
                        } else {
                            long spinUntil = System.nanoTime() + 200_000L;
                            while (!(poolClaimed = owner.tryClaimAutonomousWork())) {
                                if (System.nanoTime() >= spinUntil) {
                                    throw OwnerBusyException.INSTANCE;
                                }
                                Thread.onSpinWait();
                            }
                            // poolClaimed is set before any fallible call so cleanup releases it.
                            owner.noteClaim("pktPool");
                        }
                    }
                }
            }
            // Keep allocation inside the claim envelope so OOME selects W and releases pktPool.
            ClientboundLevelChunkPacketData[] admittedResult = new ClientboundLevelChunkPacketData[1];
            result = admittedResult;
            LevelChunkSection[] sections = chunk.getSections();
            int locked = fabrolia$readLockSections(sections);
            try {
                RegionScheduler.runSuccessBodyIfHealthy(() -> admittedResult[0] = original.call(chunk));
            } catch (Throwable bodyFailure) {
                failure = RegionScheduler.publishFatalAndSelectWinner(bodyFailure);
            }
            try {
                fabrolia$readUnlockSections(sections, locked);
            } catch (Throwable cleanupFailure) {
                failure = FailStops.publishMergedFailure(failure, cleanupFailure);
            }
        } catch (OwnerBusyException refusal) {
            // Bounded pool refusal owns no claim; caller retries on Main.
            if (!mainClaimed && !poolClaimed) {
                throw refusal;
            }
            failure = RegionScheduler.publishFatalAndSelectWinner(refusal);
        } catch (Throwable setupFailure) {
            failure = FailStops.publishMergedFailure(failure, setupFailure);
        }
        if (mainClaimed) {
            try {
                IslandCommands.mainRelease(owner);
            } catch (Throwable cleanupFailure) {
                failure = FailStops.publishMergedFailure(failure, cleanupFailure);
            }
        } else if (poolClaimed) {
            try {
                owner.clearClaim();
            } catch (Throwable cleanupFailure) {
                failure = FailStops.publishMergedFailure(failure, cleanupFailure);
            }
            try {
                owner.unitClaim.set(false);
            } catch (Throwable cleanupFailure) {
                failure = FailStops.publishMergedFailure(failure, cleanupFailure);
            }
        }
        if (failure == null) {
            try {
                // Re-check health in case a peer selected W during unlock/claim release.
                RegionScheduler.commitSuccessIfHealthy(() -> {});
            } catch (Throwable peerFailure) {
                failure = RegionScheduler.publishFatalAndSelectWinner(peerFailure);
            }
        }
        if (failure != null) {
            FailStops.<RuntimeException>rethrow(failure);
        }
        return result[0];
    }

    @Unique
    private static int fabrolia$readLockSections(LevelChunkSection[] sections) {
        int locked = 0;
        try {
            for (; locked < sections.length; locked++) {
                ((FabroliaPalettedContainerLock) (Object) sections[locked].getStates()).fabrolia$readLock();
            }
            return locked;
        } catch (Throwable t) {
            t = RegionScheduler.publishFatalAndSelectWinner(t);
            try {
                fabrolia$readUnlockSections(sections, locked);
            } catch (Throwable cleanupFailure) {
                t = FailStops.publishMergedFailure(t, cleanupFailure);
            }
            FailStops.<RuntimeException>rethrow(t);
            return locked;
        }
    }

    @Unique
    private static void fabrolia$readUnlockSections(LevelChunkSection[] sections, int locked) {
        Throwable failure = null;
        for (int i = locked - 1; i >= 0; i--) {
            try {
                ((FabroliaPalettedContainerLock) (Object) sections[i].getStates()).fabrolia$readUnlock();
            } catch (Throwable cleanupFailure) {
                failure = FailStops.publishMergedFailure(failure, cleanupFailure);
            }
        }
        if (failure != null) {
            FailStops.<RuntimeException>rethrow(failure);
        }
    }
}
