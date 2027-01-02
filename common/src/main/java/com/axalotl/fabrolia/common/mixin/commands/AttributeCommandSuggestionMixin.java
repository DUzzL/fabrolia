package com.axalotl.fabrolia.common.mixin.commands;

import com.axalotl.fabrolia.common.regions.CommandSuggestionFence;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.commands.AttributeCommand;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Entity modifier suggestions resolve selectors and materialize attributes on live entities. */
@Mixin(AttributeCommand.class)
public abstract class AttributeCommandSuggestionMixin {

    @ModifyReturnValue(method = "suggestEntityAttributeModifiers", at = @At("RETURN"), require = 1)
    private static SuggestionProvider<CommandSourceStack> fabrolia$fenceEntitySuggestions(
            SuggestionProvider<CommandSourceStack> original) {
        return CommandSuggestionFence.fenced(original);
    }
}
