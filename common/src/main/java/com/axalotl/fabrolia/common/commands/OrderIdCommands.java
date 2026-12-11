package com.axalotl.fabrolia.common.commands;

import com.axalotl.fabrolia.common.platform.PlatformPermission;
import com.axalotl.fabrolia.common.regions.OrderIdServerAccess;
import com.axalotl.fabrolia.common.regions.OrderIds;
import net.minecraft.commands.arguments.IntegerArgument;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;

import static com.axalotl.fabrolia.common.commands.FabroliaCommand.prefix;
import static net.minecraft.commands.Commands.literal;

/**
 * Debug commands of the item order IDs, kept out of {@link RegionCommand}: with the feature off,
 * RegionCommand's compiler-generated lambda names and line numbers stay those of the base
 * build, so operator output that prints its own stack (the {@code claims} command) is unchanged.
 */
final class OrderIdCommands {
    private OrderIdCommands() {}

    /** Registered only with the feature: with -Dfabrolia.orderIds=false the command tree is the base one. */
    static LiteralArgumentBuilder<CommandSourceStack> register(LiteralArgumentBuilder<CommandSourceStack> dbg,
                                                               boolean debugCommands) {
        if (!OrderIds.ENABLED) return dbg;
        dbg.then(literal("orderids").executes(ctx -> {
            String diagnostics = ctx.getSource().getServer() instanceof OrderIdServerAccess
                    ? OrderIds.diagnostics(ctx.getSource().getServer())
                    : "orderIds=false disabled";
            ctx.getSource().sendSuccess(() -> Component.literal(diagnostics), false);
            return 1;
        }));
        // Sustained slow Main: every one of the next frames parks ms inside the frame. The
        // command only arms it; the park itself runs outside this command's fence.
        if (debugCommands) dbg.then(literal("slowmain").requires(PlatformPermission.require("command.regions", 2))
                .then(Commands.argument("ms", IntegerArgument.integer(0, 2000))
                        .then(Commands.argument("frames", IntegerArgument.integer(0, 1000000))
                                .executes(ctx -> {
                                    int ms = IntegerArgument.getInteger(ctx, "ms");
                                    int frames = IntegerArgument.getInteger(ctx, "frames");
                                    OrderIds.debugSlowMain(ctx.getSource().getServer(), ms, frames);
                                    // Same reply as RegionCommand's read-only send.
                                    ctx.getSource().sendSystemMessage(prefix.copy()
                                            .append(Component.literal("").withStyle(ChatFormatting.WHITE))
                                            .append(Component.literal("slowmain " + ms + " ms for " + frames + " frames")
                                                    .withStyle(ChatFormatting.GREEN)));
                                    return 1;
                                }))));
        return dbg;
    }
}
