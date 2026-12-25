package com.axalotl.fabrolia.common.mixin.server;

import com.axalotl.fabrolia.common.parallelised.advancement.AdvancementBuffer;
import com.axalotl.fabrolia.common.regions.PlayerTurnOwnership;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.stats.Stat;
import org.spongepowered.asm.mixin.Mixin;

/** Routes off-owner stat mutations into the player's FIFO to avoid racing the owner's stat map and scoreboard. */
@Mixin(ServerPlayer.class)
public abstract class ServerPlayerStatOwnershipMixin {

    @WrapMethod(method = "awardStat(Lnet/minecraft/stats/Stat;I)V")
    private void fabrolia$awardStatOnOwner(Stat<?> stat, int count, Operation<Void> original) {
        ServerPlayer self = (ServerPlayer) (Object) this;
        if (PlayerTurnOwnership.currentThreadOwns(self)) {
            original.call(stat, count);
        } else {
            AdvancementBuffer.routeStat(self, stat, count, false);
        }
    }

    @WrapMethod(method = "resetStat(Lnet/minecraft/stats/Stat;)V")
    private void fabrolia$resetStatOnOwner(Stat<?> stat, Operation<Void> original) {
        ServerPlayer self = (ServerPlayer) (Object) this;
        if (PlayerTurnOwnership.currentThreadOwns(self)) {
            original.call(stat);
        } else {
            AdvancementBuffer.routeStat(self, stat, 0, true);
        }
    }
}
