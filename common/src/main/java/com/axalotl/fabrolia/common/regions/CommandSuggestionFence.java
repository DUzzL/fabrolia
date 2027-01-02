package com.axalotl.fabrolia.common.regions;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import com.mojang.brigadier.suggestion.Suggestions;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.suggestions.CustomSuggestion;
import net.minecraft.commands.suggestions.ServerOnlyCustomSuggestion;
import net.minecraft.commands.suggestions.SuggestionProviders;

import java.util.concurrent.CompletableFuture;

/**
 * Fences server-only command suggestion providers that resolve live entities
 * ({@code EntitySelector.findSuggestions}) so tab-completing tags, attribute modifiers or triggers
 * cannot race ticking islands while name and literal completions never stop islands.
 */
public final class CommandSuggestionFence {

    private CommandSuggestionFence() {}

    public static SuggestionProvider<CommandSourceStack> fenced(SuggestionProvider<CommandSourceStack> original) {
        ServerOnlyCustomSuggestion inner = (ServerOnlyCustomSuggestion) CustomSuggestion.unwrapOrThrow(original);
        return SuggestionProviders.serverOnly((server, context, builder) -> {
            if (!IslandCommands.requiresMainFence()) {
                return inner.generate(server, context, builder);
            }
            @SuppressWarnings("unchecked")
            CompletableFuture<Suggestions>[] result = new CompletableFuture[1];
            CommandSyntaxException[] syntax = new CommandSyntaxException[1];
            AsyncIslandPlayerTicks.runFencedMainMutation("command suggestions", () -> {
                try {
                    result[0] = inner.generate(server, context, builder);
                } catch (CommandSyntaxException thrown) {
                    syntax[0] = thrown;
                }
            });
            if (syntax[0] != null) throw syntax[0];
            return result[0];
        });
    }
}
