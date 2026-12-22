package com.axalotl.fabrolia.common.commands;

import com.axalotl.fabrolia.common.platform.PlatformPermission;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;

import java.util.function.Predicate;

import static net.minecraft.commands.Commands.literal;

public class FabroliaCommand {
    public final static Component prefix = Component.literal("§8[§f\uD83C\uDF00§8]§7 ");

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        LiteralArgumentBuilder<CommandSourceStack> main = literal("fabrolia")
                .executes(ctx -> HelpCommand.show(ctx.getSource()));
        main = main.then(literal("help").executes(ctx -> HelpCommand.show(ctx.getSource())));
        main = ConfigCommand.registerConfig(main);
        main = StatsCommand.registerStatus(main);
        main = RegionCommand.register(main);
        main = FunctionsCommand.register(main);
        dispatcher.register(main);
        registerIslandTick(dispatcher);
    }

    /**
     * Region-aware /tick extension (2026-07-14): brigadier merges same-name nodes, so this adds
     * island scopes to vanilla's /tick. The merge keeps the requirement of a node that exists and
     * drops ours, so ours belongs to the nodes only we add. Vanilla's /tick is for level 3, and so
     * is the island form of it.
     */
    static void registerIslandTick(CommandDispatcher<CommandSourceStack> dispatcher) {
        Predicate<CommandSourceStack> allowed = PlatformPermission.require("command.regions.toggle", 3);
        dispatcher.register(literal("tick")
                .then(literal("rate").then(literal("island").requires(allowed).then(literal("here")
                        .then(net.minecraft.commands.Commands.argument("tps",
                                net.minecraft.commands.arguments.FloatArgument.floatArg(0.1f, 10000f))
                                .executes(RegionCommand::tickRateIslandHere)))))
                .then(literal("sprint").then(literal("island").requires(allowed).then(literal("here")
                        .then(net.minecraft.commands.Commands.argument("ticks",
                                net.minecraft.commands.arguments.LongArgument.longArg(1, 1000000))
                                .executes(RegionCommand::tickSprintIslandHere))))));
    }
}
