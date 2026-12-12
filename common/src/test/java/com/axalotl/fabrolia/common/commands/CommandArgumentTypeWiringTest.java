package com.axalotl.fabrolia.common.commands;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Minecraft 26.4 converts every argument node while it builds the command tree
 * ({@code SerializableArgument.castOrThrow}) and throws for a raw brigadier argument type. A node
 * registered only with {@code -Dfabrolia.debugCommands=true} would stop that server at start and
 * on {@code /reload}, where no default run sees it. Arguments use the
 * {@code net.minecraft.commands.arguments} types.
 */
class CommandArgumentTypeWiringTest {

    @Test
    void noCommandUsesARawBrigadierArgumentType() throws Exception {
        List<String> hits = new ArrayList<>();
        try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
            for (Path file : (Iterable<Path>) files.filter(p -> p.toString().endsWith(".java"))::iterator) {
                List<String> lines = Files.readAllLines(file);
                for (int i = 0; i < lines.size(); i++) {
                    if (lines.get(i).contains("com.mojang.brigadier.arguments.")) {
                        hits.add(file + ":" + (i + 1));
                    }
                }
            }
        }
        assertTrue(hits.isEmpty(), "raw brigadier argument types: " + hits);
    }
}
