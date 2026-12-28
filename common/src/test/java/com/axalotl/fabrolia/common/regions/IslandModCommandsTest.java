package com.axalotl.fabrolia.common.regions;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.commands.ParseBox;
import net.minecraft.commands.ParseContext;
import net.minecraft.commands.arguments.ValidationWrapper;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.world.flag.FeatureFlags;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Which commands of another mod an island runs itself ({@link IslandModCommands}). */
final class IslandModCommandsTest {

    private static ParseBox box;
    private static ParseContext context;

    @BeforeAll
    static void bootstrap() {
        box = FunctionPlanFixture.commandsForTest().parseBox();
        context = new ParseContext.Simple(LevelBasedPermissionSet.OWNER,
                VanillaRegistries.createWorldLookup(), FeatureFlags.VANILLA_SET,
                ValidationWrapper.Provider.IMMEDIATE);
    }

    private static boolean stays(String command, boolean ownsSource) {
        try {
            return IslandModCommands.staysInIsland(
                    FunctionIR.stagesOf(box.parse(command, context).unpack()), ownsSource);
        } catch (CommandSyntaxException syntax) {
            throw new AssertionError(command, syntax);
        }
    }

    @Test
    void messagesStayWhomeverTheySelect() {
        for (String command : List.of("say hello", "me waves", "tellraw @a \"x\"", "title @a title \"x\"",
                "msg @a x", "tell Steve x", "w Steve x", "stopsound @a",
                "particle minecraft:flame ~ ~ ~", "playsound minecraft:block.anvil.land master @a",
                "execute as @a at @s if block ~ ~-1 ~ minecraft:stone run tellraw @s \"x\"",
                "execute run say x")) {
            assertTrue(stays(command, false), command);
        }
    }

    @Test
    void aChangeOfTheSourceAloneStaysWithItsOwner() {
        for (String command : List.of("give @s minecraft:stone", "clear", "clear @s", "effect clear",
                "effect give @s minecraft:speed 10", "xp add @s 5", "experience set @s 3 levels",
                "attribute @s minecraft:scale base set 2", "enchant @s minecraft:sharpness", "tag @s add x")) {
            assertTrue(stays(command, true), command);
            assertFalse(stays(command, false), () -> "the source stands in another island: " + command);
        }
    }

    @Test
    void aSlotConditionCanUnpackAnUnopenedLootChestBeforeSendingTheMessage() {
        assertFalse(stays("execute if items block 2048 64 0 container.* minecraft:diamond run say found", true));
        assertFalse(stays("execute unless items block 2048 64 0 container.* minecraft:diamond run say missing", true));
        assertFalse(stays("execute if slots block 2048 64 0 container.* run say found", true));
    }

    @Test
    void whateverCanReachFartherGoesToMain() {
        for (String command : List.of("give @a minecraft:stone", "give Steve minecraft:stone", "clear @a",
                "effect give @e[distance=..5] minecraft:speed", "xp add @p 5", "tag @e add x",
                "tp @s 0 70 0", "tp 0 70 0", "kill @s", "kill", "setblock ~ ~ ~ minecraft:stone",
                "fill ~ ~ ~ ~5 ~ ~ minecraft:stone", "summon minecraft:pig", "gamemode creative @s",
                "scoreboard players add x y 1", "time set day", "damage @s 5", "ride @s dismount",
                // the entity behind @s changes
                "execute as @a run give @s minecraft:stone", "execute at @s run setblock ~ ~ ~ minecraft:stone",
                // parts of execute that write
                "execute store result score x y run say x", "execute summon minecraft:pig run say x",
                "execute run execute run say x",
                // no command behind it
                "execute if entity @a")) {
            assertFalse(stays(command, true), command);
        }
    }
}
