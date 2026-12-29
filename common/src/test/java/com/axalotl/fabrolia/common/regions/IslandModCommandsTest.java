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

import static com.axalotl.fabrolia.common.regions.IslandModCommands.Route.IMMEDIATE_MAIN;
import static com.axalotl.fabrolia.common.regions.IslandModCommands.Route.INLINE;
import static com.axalotl.fabrolia.common.regions.IslandModCommands.Route.MAIN;
import static org.junit.jupiter.api.Assertions.assertEquals;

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

    private static IslandModCommands.Route route(String command, boolean ownsSource) {
        try {
            return IslandModCommands.route(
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
            assertEquals(INLINE, route(command, false), command);
        }
    }

    @Test
    void aChangeOfTheSourceAloneStaysWithItsOwner() {
        for (String command : List.of("give @s minecraft:stone", "clear", "clear @s", "effect clear",
                "effect give @s minecraft:speed 10", "xp add @s 5", "experience set @s 3 levels",
                "attribute @s minecraft:scale base set 2", "enchant @s minecraft:sharpness", "tag @s add x")) {
            assertEquals(INLINE, route(command, true), command);
            assertEquals(MAIN, route(command, false), () -> "the source stands in another island: " + command);
        }
    }

    @Test
    void aSlotConditionCanUnpackAnUnopenedLootChestBeforeSendingTheMessage() {
        assertEquals(IMMEDIATE_MAIN, route("execute if items block 2048 64 0 container.* minecraft:diamond run say found", true));
        assertEquals(IMMEDIATE_MAIN, route("execute unless items block 2048 64 0 container.* minecraft:diamond run say missing", true));
        assertEquals(IMMEDIATE_MAIN, route("execute if slots block 2048 64 0 container.* run say found", true));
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
                "execute store result score x y if slots block 2048 64 0 container.* run say found",
                "execute if slots block 2048 64 0 container.* run setblock 4 64 4 minecraft:stone",
                "execute run execute run say x",
                // no command behind it
                "execute if entity @a")) {
            assertEquals(MAIN, route(command, true), command);
        }
    }
}
