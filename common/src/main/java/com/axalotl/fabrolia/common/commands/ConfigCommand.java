package com.axalotl.fabrolia.common.commands;

import com.axalotl.fabrolia.common.config.FabroliaConfig;
import com.axalotl.fabrolia.common.config.OptimizationStatuses;
import com.axalotl.fabrolia.common.config.OptimizationStatuses.Feature;
import com.axalotl.fabrolia.common.platform.PlatformPermission;
import com.axalotl.fabrolia.common.platform.PlatformUtils;
import net.minecraft.commands.arguments.BooleanArgument;
import net.minecraft.commands.arguments.StringArgument;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.suggestions.SuggestionProviders;
import net.minecraft.commands.arguments.IdentifierArgument;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.Identifier;

import java.util.ArrayList;
import java.util.Set;

import static com.axalotl.fabrolia.common.commands.FabroliaCommand.prefix;
import static net.minecraft.commands.Commands.literal;

public class ConfigCommand {

    public static LiteralArgumentBuilder<CommandSourceStack> registerConfig(LiteralArgumentBuilder<CommandSourceStack> root) {
        LiteralArgumentBuilder<CommandSourceStack> config = literal("config")
                .requires(PlatformPermission.require("command.config", 4))
                .then(buildToggleCommand())
                .then(buildReloadCommand())
                .then(buildSynchronizedEntitiesCommand())
                .then(buildFabroliaEntitySpawnCommand())
                .then(buildFabroliaRandomTicksCommand())
                .then(buildFabroliaDespawnCommand());
        if (PlatformUtils.isModLoaded("vmp")) {
            config = config.then(buildFabroliaVmpTrackingCommand());
        }
        return root.then(config);
    }

    private static LiteralArgumentBuilder<CommandSourceStack> buildReloadCommand() {
        return literal("reload")
                .executes(ctx -> {
                    if (!com.axalotl.fabrolia.common.regions.RegionalPlayerEntityTicksV2
                            .isPhysicalServerThread(ctx.getSource().getServer())) {
                        MutableComponent msg = prefix.copy()
                                .append(Component.literal(
                                        "Configuration may only be reloaded on the server thread.")
                                        .withStyle(style -> style.withColor(ChatFormatting.RED)));
                        ctx.getSource().sendFailure(msg);
                        return 0;
                    }
                    LifecycleKeys live = LifecycleKeys.capture();
                    String kept;
                    try {
                        PlatformUtils.reloadConfig();
                    } finally {
                        // Also after a reload that failed halfway (a broken file).
                        kept = live.restoreChanged();
                    }

                    boolean playerPreferenceApplied = com.axalotl.fabrolia.common.regions
                            .RegionalPlayerEntityTicksV2.applyConfiguredPreference(
                                    ctx.getSource().getServer());
                    OptimizationStatuses.refresh();
                    if (kept != null) {
                        MutableComponent keptMsg = prefix.copy()
                                .append(Component.literal("Kept the running " + kept
                                        + ": these change only through their runtime commands "
                                        + "(/fabrolia config toggle, /fabrolia regions on|off) "
                                        + "or at the next restart.")
                                        .withStyle(style -> style.withColor(ChatFormatting.YELLOW)));
                        ctx.getSource().sendSuccess(() -> keptMsg, true);
                    }
                    if (FabroliaConfig.enablePlayerTickActor && !playerPreferenceApplied) {
                        String reason = com.axalotl.fabrolia.common.regions
                                .RegionalPlayerEntityTicksV2.refusalReason(
                                        ctx.getSource().getServer());
                        MutableComponent msg = prefix.copy()
                                .append(Component.literal(
                                        "Configuration reloaded, but saved player ticks remain "
                                                + "fail-closed: " + String.valueOf(reason))
                                        .withStyle(style -> style.withColor(ChatFormatting.YELLOW)));
                        ctx.getSource().sendFailure(msg);
                        return 0;
                    }

                    MutableComponent msg = prefix.copy()
                            .append(Component.literal("Configuration reloaded successfully.")
                                    .withStyle(style -> style.withColor(ChatFormatting.GREEN)));
                    ctx.getSource().sendSuccess(() -> msg, true);
                    return 1;
                });
    }

    private static LiteralArgumentBuilder<CommandSourceStack> buildToggleCommand() {
        return literal("toggle").executes(ctx -> {
            // Workers read disabled live; flipping it while active drops guards before collapse.
            if (!FabroliaConfig.disabled && com.axalotl.fabrolia.common.regions.RegionScheduler.isActive()) {
                sendErrorMessage(ctx, "Region threading is running: ", "run /fabrolia regions off first",
                        ", then toggle.");
                return 0;
            }
            FabroliaConfig.disabled = !FabroliaConfig.disabled;
            FabroliaCommand.saveConfig(ctx.getSource());
            OptimizationStatuses.changedBy(Feature.FABROLIA, !FabroliaConfig.disabled, ctx.getSource().getTextName());

            sendMessage(ctx, "Fabrolia is now ",
                    FabroliaConfig.disabled ? "disabled" : "enabled",
                    true);
            return 1;
        });
    }

    private static LiteralArgumentBuilder<CommandSourceStack> buildSynchronizedEntitiesCommand() {
        return literal("synchronizedEntities")
                .executes(ctx -> {
                    displaySynchronizedEntities(ctx);
                    return 1;
                })
                .then(buildAddEntityCommand())
                .then(buildRemoveEntityCommand());
    }

    private static LiteralArgumentBuilder<CommandSourceStack> buildAddEntityCommand() {
        return literal("add")
                .then(Commands.argument("entity", IdentifierArgument.id())
                        .suggests(SuggestionProviders.serverOnly((_, _, builder) -> {
                            BuiltInRegistries.ENTITY_TYPE.keySet().forEach(
                                    id -> builder.suggest(id.toString())
                            );
                            BuiltInRegistries.ENTITY_TYPE.keySet().stream()
                                    .map(Identifier::getNamespace)
                                    .distinct()
                                    .forEach(ns -> builder.suggest(ns + ":*"));
                            return builder.buildFuture();
                        }))
                        .executes(ConfigCommand::addEntity)
                )
                .then(Commands.argument("namespace", StringArgument.greedyString())
                        .executes(ConfigCommand::addNamespace)
                );
    }

    private static LiteralArgumentBuilder<CommandSourceStack> buildRemoveEntityCommand() {
        return literal("remove")
                .then(Commands.argument("entity", IdentifierArgument.id())
                        .suggests(SuggestionProviders.serverOnly((_, _, builder) -> {
                            FabroliaConfig.synchronizedEntities.forEach(builder::suggest);
                            return builder.buildFuture();
                        }))
                        .executes(ConfigCommand::removeEntity)
                )
                .then(Commands.argument("namespace", StringArgument.greedyString())
                        .executes(ConfigCommand::removeNamespace)
                );
    }

    private static LiteralArgumentBuilder<CommandSourceStack> buildFabroliaEntitySpawnCommand() {
        return literal("setFabroliaEntitySpawn")
                .executes(ctx -> {
                    sendMessage(ctx, "Current value of fabrolia entity spawn: ",
                            String.valueOf(FabroliaConfig.enableFabroliaSpawn),
                            false);
                    return 1;
                })
                .then(Commands.argument("value", BooleanArgument.bool())
                        .executes(ctx -> {
                            boolean value = BooleanArgument.getBool(ctx, "value");
                            if (FabroliaConfig.enableFabroliaSpawn != value) {
                                FabroliaConfig.enableFabroliaSpawn = value;
                                OptimizationStatuses.changedBy(Feature.SPAWN, value, ctx.getSource().getTextName());
                            }

                            sendMessage(ctx, "Fabrolia Entity Spawn set to ",
                                    value + " (runtime only, not saved)",
                                    true);
                            return 1;
                        })
                );
    }

    private static LiteralArgumentBuilder<CommandSourceStack> buildFabroliaRandomTicksCommand() {
        return literal("setFabroliaRandomTicks")
                .executes(ctx -> {
                    sendMessage(ctx, "Current value of fabrolia random ticks: ",
                            String.valueOf(FabroliaConfig.enableFabroliaRandomTicks),
                            false);
                    return 1;
                })
                .then(Commands.argument("value", BooleanArgument.bool())
                        .executes(ctx -> {
                            boolean value = BooleanArgument.getBool(ctx, "value");
                            if (FabroliaConfig.enableFabroliaRandomTicks != value) {
                                FabroliaConfig.enableFabroliaRandomTicks = value;
                                OptimizationStatuses.changedBy(Feature.RANDOM_TICKS, value, ctx.getSource().getTextName());
                            }

                            sendMessage(ctx, "Fabrolia Random Ticks set to ",
                                    value + " (runtime only, not saved)",
                                    true);
                            return 1;
                        })
                );
    }

    private static LiteralArgumentBuilder<CommandSourceStack> buildFabroliaDespawnCommand() {
        return literal("setFabroliaDespawn")
                .executes(ctx -> {
                    sendMessage(ctx, "Current value of fabrolia despawn: ",
                            String.valueOf(FabroliaConfig.enableFabroliaDespawn),
                            false);
                    return 1;
                })
                .then(Commands.argument("value", BooleanArgument.bool())
                        .executes(ctx -> {
                            boolean value = BooleanArgument.getBool(ctx, "value");
                            if (FabroliaConfig.enableFabroliaDespawn != value) {
                                FabroliaConfig.enableFabroliaDespawn = value;
                                OptimizationStatuses.changedBy(Feature.FLAT_DESPAWN, value, ctx.getSource().getTextName());
                            }

                            sendMessage(ctx, "Fabrolia Despawn set to ",
                                    value + " (runtime only, not saved)",
                                    true);
                            return 1;
                        })
                );
    }

    private static LiteralArgumentBuilder<CommandSourceStack> buildFabroliaVmpTrackingCommand() {
        return literal("setFabroliaVmpTracking")
                .executes(ctx -> {
                    sendMessage(ctx, "Current value of fabrolia VMP tracking: ",
                            String.valueOf(FabroliaConfig.enableFabroliaVmpTracking),
                            false);
                    return 1;
                })
                .then(Commands.argument("value", BooleanArgument.bool())
                        .executes(ctx -> {
                            boolean value = BooleanArgument.getBool(ctx, "value");
                            if (FabroliaConfig.enableFabroliaVmpTracking != value) {
                                FabroliaConfig.enableFabroliaVmpTracking = value;
                                FabroliaCommand.saveConfig(ctx.getSource());
                                OptimizationStatuses.changedBy(Feature.TRACKING, value, ctx.getSource().getTextName());
                            }

                            sendMessage(ctx, "Fabrolia VMP Tracking set to ",
                                    String.valueOf(value),
                                    true);
                            return 1;
                        })
                );
    }

    private static void displaySynchronizedEntities(CommandContext<CommandSourceStack> ctx) {
        Set<String> entities = FabroliaConfig.synchronizedEntities;
        MutableComponent message = prefix.copy()
                .append(Component.literal("Synchronized Entities: ")
                        .withStyle(style -> style.withColor(ChatFormatting.WHITE)));

        if (entities.isEmpty()) {
            message.append(Component.literal("No entities synchronized.")
                    .withStyle(style -> style.withColor(ChatFormatting.RED)));
        } else {
            message.append(Component.literal("\n"));
            entities.forEach(entity ->
                    message.append(Component.literal("- ").withStyle(style -> style.withColor(ChatFormatting.GREEN)))
                            .append(Component.literal(entity).withStyle(style -> style.withColor(ChatFormatting.YELLOW)))
                            .append(Component.literal("\n"))
            );
        }

        ctx.getSource().sendSuccess(() -> message, false);
    }

    private static int addEntity(CommandContext<CommandSourceStack> ctx) {
        Identifier id = IdentifierArgument.getId(ctx, "entity");

        if (!BuiltInRegistries.ENTITY_TYPE.containsKey(id)) {
            sendErrorMessage(ctx, "Error entity class ", id.toString(), " does not exist.");
            return 0;
        }

        if (FabroliaConfig.isEntitySynchronized(id)) {
            sendErrorMessage(ctx, "Error entity class ", id.toString(), " is already synchronized.");
            return 0;
        }

        FabroliaConfig.syncEntity(id.toString());
        FabroliaCommand.saveConfig(ctx.getSource());
        sendMessage(ctx, "Entity class ", id.toString(),
                " has been added to the synchronized list.");
        return 1;
    }

    private static int addNamespace(CommandContext<CommandSourceStack> ctx) {
        String namespace = StringArgument.getString(ctx, "namespace");

        if (!FabroliaConfig.matchesExistingNamespaceWildcard(namespace)) {
            sendErrorMessage(ctx, "Error namespace ", namespace, " does not exist.");
            return 0;
        }
        if (FabroliaConfig.synchronizedEntities.contains(namespace)) {
            sendErrorMessage(ctx, "Error namespace ", namespace, " is already synchronized.");
            return 0;
        }
        FabroliaConfig.syncEntity(namespace);
        FabroliaCommand.saveConfig(ctx.getSource());
        sendMessage(ctx, "All entities with namespace ", namespace,
                " have been added to the synchronized list.");
        return 1;
    }

    private static int removeEntity(CommandContext<CommandSourceStack> ctx) {
        Identifier id = IdentifierArgument.getId(ctx, "entity");

        // Only an exact entry can be removed; wildcard matches stay synchronized until the wildcard is removed.
        if (!FabroliaConfig.synchronizedEntities.contains(id.toString())) {
            String wildcard = id.getNamespace() + ":*";
            if (FabroliaConfig.synchronizedEntities.contains(wildcard)) {
                sendErrorMessage(ctx, "Error entity class ", id.toString(),
                        " is synchronized through " + wildcard + "; remove that entry instead.");
            } else {
                sendErrorMessage(ctx, "Error entity class ", id.toString(),
                        " is not in the synchronized list.");
            }
            return 0;
        }

        FabroliaConfig.removeEntity(id.toString());
        FabroliaCommand.saveConfig(ctx.getSource());
        sendMessage(ctx, "Entity class ", id.toString(),
                " has been removed from synchronized list.");
        return 1;
    }

    private static int removeNamespace(CommandContext<CommandSourceStack> ctx) {
        String namespace = StringArgument.getString(ctx, "namespace");

        if (!FabroliaConfig.synchronizedEntities.contains(namespace)) {
            sendErrorMessage(ctx, "Error namespace ", namespace, " is not in the synchronized list.");
            return 0;
        }

        FabroliaConfig.removeEntity(namespace);
        FabroliaCommand.saveConfig(ctx.getSource());
        sendMessage(ctx, "All entities with namespace ", namespace,
                " have been removed from synchronized list.");
        return 1;
    }

    /** Keys reload must not flip live; workers read them directly, so only runtime commands or restart change them. */
    record LifecycleKeys(boolean disabled, boolean enableRegionThreading, int regionWorkerCount, String regionWorkerCores) {
        static LifecycleKeys capture() {
            return new LifecycleKeys(FabroliaConfig.disabled, FabroliaConfig.enableRegionThreading,
                    FabroliaConfig.regionWorkerCount, FabroliaConfig.regionWorkerCores);
        }

        /** Restores every key the reload changed; returns their names, or null. */
        String restoreChanged() {
            ArrayList<String> kept = new ArrayList<>();
            if (FabroliaConfig.disabled != disabled) kept.add("disabled=" + disabled);
            if (FabroliaConfig.enableRegionThreading != enableRegionThreading) {
                kept.add("enableRegionThreading=" + enableRegionThreading);
            }
            if (FabroliaConfig.regionWorkerCount != regionWorkerCount) kept.add("regionWorkerCount=" + regionWorkerCount);
            if (!regionWorkerCores.equals(FabroliaConfig.regionWorkerCores)) kept.add("regionWorkerCores=" + regionWorkerCores);
            if (kept.isEmpty()) return null;
            FabroliaConfig.disabled = disabled;
            FabroliaConfig.enableRegionThreading = enableRegionThreading;
            FabroliaConfig.regionWorkerCount = regionWorkerCount;
            FabroliaConfig.regionWorkerCores = regionWorkerCores;
            FabroliaConfig.onConfigLoaded();
            return String.join(", ", kept);
        }
    }

    private static void sendMessage(CommandContext<CommandSourceStack> ctx, String prefix,
                                    String highlight, boolean broadcast) {
        MutableComponent message = FabroliaCommand.prefix.copy()
                .append(Component.literal(prefix).withStyle(style -> style.withColor(ChatFormatting.WHITE)))
                .append(Component.literal(highlight).withStyle(style -> style.withColor(ChatFormatting.GREEN)));
        ctx.getSource().sendSuccess(() -> message, broadcast);
    }

    private static void sendMessage(CommandContext<CommandSourceStack> ctx, String prefix,
                                    String highlight, String suffix) {
        MutableComponent message = FabroliaCommand.prefix.copy()
                .append(Component.literal(prefix).withStyle(style -> style.withColor(ChatFormatting.WHITE)))
                .append(Component.literal(highlight).withStyle(style -> style.withColor(ChatFormatting.GREEN)))
                .append(Component.literal(suffix).withStyle(style -> style.withColor(ChatFormatting.WHITE)));
        ctx.getSource().sendSuccess(() -> message, true);
    }

    private static void sendErrorMessage(CommandContext<CommandSourceStack> ctx, String prefix,
                                         String error, String suffix) {
        MutableComponent message = FabroliaCommand.prefix.copy()
                .append(Component.literal(prefix).withStyle(style -> style.withColor(ChatFormatting.RED)))
                .append(Component.literal(error).withStyle(style -> style.withColor(ChatFormatting.RED)))
                .append(Component.literal(suffix).withStyle(style -> style.withColor(ChatFormatting.RED)));
        ctx.getSource().sendFailure(message);
    }
}
