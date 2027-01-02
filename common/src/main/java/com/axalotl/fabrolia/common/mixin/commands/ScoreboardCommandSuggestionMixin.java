package com.axalotl.fabrolia.common.mixin.commands;

import com.axalotl.fabrolia.common.regions.CommandSuggestionFence;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.commands.ScoreboardCommand;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Trigger enable suggestions resolve entity selectors (including nbt and predicate filters) on Main. */
@Mixin(ScoreboardCommand.class)
public abstract class ScoreboardCommandSuggestionMixin {

    @ModifyReturnValue(method = "suggestTargetTriggers", at = @At("RETURN"), require = 1)
    private static SuggestionProvider<CommandSourceStack> fabrolia$fenceEntitySuggestions(
            SuggestionProvider<CommandSourceStack> original) {
        return CommandSuggestionFence.fenced(original);
    }
}
