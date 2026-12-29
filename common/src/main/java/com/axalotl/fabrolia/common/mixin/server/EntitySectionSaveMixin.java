package com.axalotl.fabrolia.common.mixin.server;

import com.axalotl.fabrolia.common.regions.IslandCommands;
import com.axalotl.fabrolia.common.regions.IslandRegistry;
import com.axalotl.fabrolia.common.regions.IslandUnitAdmission;
import com.axalotl.fabrolia.common.regions.NetherPortalPlayerAccess;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.RegionizedServer;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

import java.util.function.Consumer;

/**
 * Serializes entity chunk sections under the owning island's claim so autosaves and unloads
 * do not read torn live entity NBT. {@code storeChunkSections} runs inside
 * {@code chunksToUnload.removeIf} on Main, so it only tries for the claim (yielding on
 * busy/queued islands unless an aged retry lease permits contention) instead of a blocking
 * pump that could re-enter the iterated set.
 */
@Mixin(PersistentEntitySectionManager.class)
public abstract class EntitySectionSaveMixin {

    @WrapMethod(method = "saveAll")
    private void fabrolia$fullEntitySave(Operation<Void> original) {
        IslandUnitAdmission.runFullEntitySave(this, () -> original.call());
    }

    @WrapMethod(method = "storeChunkSections")
    private boolean fabrolia$ownerSafeEntitySave(long chunkPos, Consumer<?> onRemove, Operation<Boolean> original) {
        // The manager carries no level ref; find its async runtime across the loaded levels.
        for (RegionizedServer rs : RegionScheduler.allAsync()) {
            if (((Object) this) != rs.entityManagerHandle()) {
                continue;
            }
            if (rs.currentThreadHoldsAllClaims()) {
                return fabrolia$runEntitySaveBody(chunkPos, onRemove, original);
            }
            IslandRegistry.PIsland owner = rs.islandOwnerOfChunk(chunkPos);
            if (owner == null) {
                break;
            }
            if (IslandCommands.mainHolds(owner)) {
                return fabrolia$runOptionalEntitySave(chunkPos, onRemove, original);
            }
            // Non-blocking: yields if a unit is in flight or queued, unless PersistentEntityUnloadRetryMixin
            // attached an aged retry lease.
            return IslandUnitAdmission.saveUnderMainClaim(this, chunkPos, owner,
                    () -> fabrolia$runOptionalEntitySave(chunkPos, onRemove, original));
        }
        return fabrolia$runOptionalEntitySave(chunkPos, onRemove, original);
    }

    @Unique
    private boolean fabrolia$runOptionalEntitySave(long chunkPos, Consumer<?> onRemove, Operation<Boolean> original) {
        try (var admission = NetherPortalPlayerAccess.tryBeginEntitySave(this, chunkPos)) {
            if (admission == null) return false;
            return fabrolia$runEntitySaveBody(chunkPos, onRemove, original);
        } catch (Throwable failure) {
            IslandCommands.publishAndPropagate(failure);
            return false;
        }
    }

    @Unique
    private static boolean fabrolia$runEntitySaveBody(
            long chunkPos, Consumer<?> onRemove, Operation<Boolean> original) {
        try {
            return RegionScheduler.callSuccessBooleanIfHealthy(() -> original.call(chunkPos, onRemove));
        } catch (Throwable failure) {
            IslandCommands.publishAndPropagate(failure);
            return false;
        }
    }
}
