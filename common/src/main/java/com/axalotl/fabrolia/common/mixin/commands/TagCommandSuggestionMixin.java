package com.axalotl.fabrolia.common.mixin.commands;

import com.axalotl.fabrolia.common.regions.CommandSuggestionFence;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.commands.TagCommand;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Tag removal suggestions resolve selectors and iterate live entities' unsynchronized tag sets. */
@Mixin(TagCommand.class)
public abstract class TagCommandSuggestionMixin {

    @ModifyReturnValue(method = "suggestEntityTags", at = @At("RETURN"), require = 1)
    private static SuggestionProvider<CommandSourceStack> fabrolia$fenceEntitySuggestions(
            SuggestionProvider<CommandSourceStack> original) {
        return CommandSuggestionFence.fenced(original);
    }
}
