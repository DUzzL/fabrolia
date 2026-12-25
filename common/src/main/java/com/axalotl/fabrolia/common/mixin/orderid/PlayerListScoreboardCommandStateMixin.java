package com.axalotl.fabrolia.common.mixin.orderid;

import com.axalotl.fabrolia.common.regions.CommandState;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import org.spongepowered.asm.mixin.Mixin;

/**
 * Takes the read side of {@link CommandState} during unfenced join scoreboard sync so inline
 * command-state writes cannot mutate a holder's score map during iteration.
 */
@Mixin(PlayerList.class)
public abstract class PlayerListScoreboardCommandStateMixin {

    @WrapMethod(method = "updateEntireScoreboard")
    private void fabrolia$scoreboardSyncReadsCommandState(ServerScoreboard scoreboard, ServerPlayer player,
                                                          Operation<Void> original) {
        CommandState.read(() -> {
            original.call(scoreboard, player);
        });
    }
}
