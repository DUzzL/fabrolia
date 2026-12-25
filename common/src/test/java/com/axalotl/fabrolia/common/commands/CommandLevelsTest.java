package com.axalotl.fabrolia.common.commands;

import com.axalotl.fabrolia.common.platform.TestMinecraftPlatform;
import com.axalotl.fabrolia.common.testsupport.TestSources;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.tree.CommandNode;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.server.permissions.Permission;
import net.minecraft.server.permissions.PermissionCheck;
import net.minecraft.server.permissions.PermissionProviderCheck;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Who may run a command: the README's tables are the promise. */
class CommandLevelsTest {

    private static final Pattern ROW = Pattern.compile("(?m)^\\| `(/fabrolia[^`]*)` \\| (?:(\\d) \\| )?");

    @BeforeAll
    static void bootstrapMinecraft() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        TestMinecraftPlatform.install();
    }

    @Test
    void everyCommandNeedsTheLevelTheReadmeNames() throws Exception {
        String readme = TestSources.repoSourceOrSkip("README.md");
        CommandNode<CommandSourceStack> root =
                FunctionsCommand.register(RegionCommand.register(
                        StatsCommand.registerStatus(Commands.literal("fabrolia")))).build();
        int rows = 0;
        for (Matcher row = ROW.matcher(readme); row.find(); ) {
            String command = row.group(1).replace("\\|", "|");
            // The config commands ask the loader platform which mods are installed.
            if (command.startsWith("/fabrolia config")) continue;
            int promised = row.group(2) == null ? 0 : Integer.parseInt(row.group(2));
            check(root, command.split(" "), 1, 0, promised, command);
            rows++;
        }
        assertTrue(rows > 10, "the README's command tables were not found");
    }

    /**
     * Brigadier merges our {@code /tick} into vanilla's and keeps vanilla's requirement of every
     * node that exists there, so a requirement on {@code tick} itself is lost.
     */
    @Test
    void theIslandFormsOfTickKeepTheirOwnRequirement() {
        CommandDispatcher<CommandSourceStack> dispatcher = new CommandDispatcher<>();
        dispatcher.register(Commands.literal("tick").then(Commands.literal("rate")).then(Commands.literal("sprint")));
        FabroliaCommand.registerIslandTick(dispatcher);
        CommandNode<CommandSourceStack> tick = dispatcher.getRoot().getChild("tick");
        assertEquals(3, level(tick.getChild("rate").getChild("island")));
        assertEquals(3, level(tick.getChild("sprint").getChild("island")));
    }

    /** Walks the literal words of a README command; a player needs the highest level on the way. */
    private static void check(CommandNode<CommandSourceStack> node, String[] words, int at, int needed,
                              int promised, String command) {
        needed = Math.max(needed, level(node));
        if (at == words.length || words[at].startsWith("<") || words[at].startsWith("[")) {
            assertEquals(promised, needed, command);
            return;
        }
        for (String word : words[at].split("\\|")) {
            CommandNode<CommandSourceStack> child = node.getChild(word);
            assertNotNull(child, command + ": no '" + word + "'");
            check(child, words, at + 1, needed, promised, command);
        }
    }

    private static int level(CommandNode<CommandSourceStack> node) {
        return node.getRequirement() instanceof PermissionProviderCheck<?> check
                && check.test() instanceof PermissionCheck.Require require
                && require.permission() instanceof Permission.HasCommandLevel needed
                ? needed.level().id() : 0;
    }
}
