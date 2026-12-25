package com.axalotl.fabrolia.common.mixin.entity;

import com.axalotl.fabrolia.api.utils.SyncItemPickup;
import com.axalotl.fabrolia.common.regions.RaiderLoadClaim;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.raid.Raid;
import net.minecraft.world.entity.raid.Raider;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.storage.ValueInput;
import org.spongepowered.asm.mixin.Mixin;

import java.util.Optional;
import java.util.OptionalInt;

@Mixin(Raider.class)
public class RaiderMixin {

    /** Main rejoining a loaded raider to its raid holds the raid island's claim. */
    @WrapMethod(method = "readAdditionalSaveData")
    private void fabrolia$loadUnderRaidOwner(ValueInput input, Operation<Void> original) {
        if (((Raider) (Object) this).level() instanceof ServerLevel level) {
            Optional<Integer> raidId = input.getInt("RaidId");
            RaiderLoadClaim.runLoad(level,
                    raidId.isPresent() ? OptionalInt.of(raidId.get()) : OptionalInt.empty(),
                    () -> original.call(input));
        } else {
            original.call(input);
        }
    }

    @WrapMethod(method = "pickUpItem")
    private void pickUpItem(ServerLevel level, ItemEntity entity, Operation<Void> original) {
        SyncItemPickup.wrap(level, entity, () -> {
            Raid raid = ((Raider) (Object) this).getCurrentRaid();
            // Vanilla constructs its ominous banner from a white banner. Two different
            // items can compete for one wave's vacant leader slot.
            if (raid != null && entity.getItem().is(Items.BANNER.white())) {
                synchronized (raid) {
                    original.call(level, entity);
                }
            } else {
                original.call(level, entity);
            }
        });
    }
}
