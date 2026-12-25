package com.axalotl.fabrolia.common.mixin.commands;

import com.axalotl.fabrolia.common.utils.SelectorIndex;
import net.minecraft.world.scores.Scoreboard;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import java.util.Map;

/** Lets {@link SelectorIndex} see whether listing an objective is cheaper than walking entities. */
@Mixin(Scoreboard.class)
public abstract class SelectorScoreHoldersMixin implements SelectorIndex.Holders {

    @Shadow
    @Final
    private Map<String, ?> playerScores;

    @Override
    public int fabrolia$holderCount() {
        return this.playerScores.size();
    }
}
