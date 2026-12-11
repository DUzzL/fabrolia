package com.axalotl.fabrolia.common.mixin.orderid;

import com.axalotl.fabrolia.common.regions.CommandState;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import org.spongepowered.asm.mixin.Mixin;

/**
 * Design 12: a joining player's scoreboard sync runs on Main without a fence and lists every
 * holder's score of each displayed objective. It takes the read side of {@link CommandState} so an
 * inline command-state command does not change a holder's score map under the iteration.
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
