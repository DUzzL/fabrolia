package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CommandStateGrammarTest {

    private static CommandState.Plan ok(String cmd) {
        CommandState.Plan p = CommandState.parse(cmd);
        assertTrue(p.ok(), () -> cmd + " -> " + p.reason());
        return p;
    }

    private static void rejected(String cmd) {
        assertFalse(CommandState.parse(cmd).ok(), cmd);
    }

    @Test
    void parityFixtureCommandsAreCommandState() {
        assertArrayEquals(new String[]{"#seq"}, ok("scoreboard players add #seq cb_ord 1").holders());
        ok("data modify storage parity:cb ev append value \"r3\"");
        assertArrayEquals(new String[]{"#winner", "#winner"},
                ok("execute if score #winner cb_ord matches 0 run scoreboard players set #winner cb_ord 7").holders());
        assertArrayEquals(new String[]{"#gt_3"},
                ok("execute store result score #gt_3 cb_ord run time query gametime").holders());
        assertArrayEquals(new String[]{"#val_1"},
                ok("execute store result score #val_1 rs_seq run random value 1..1000000 parity:shared_seq").holders());
        assertArrayEquals(new String[]{"#ord_2", "#seq"},
                ok("scoreboard players operation #ord_2 cb_ord = #seq cb_ord").holders());
    }

    @Test
    void perfWorkloadCommandsAreCommandState() {
        ok("scoreboard players add #shared perf_cmd 1");
        ok("data modify storage perf:cmd shared set value 307");
        ok("scoreboard players add #imp_shared perf_cmd 1");
        ok("/data modify storage perf:cmd imp_last set value 12");
        ok("scoreboard players get #shared perf_cmd");
    }

    @Test
    void blockReadsCarryTheirCoordinates() {
        assertArrayEquals(new String[]{"~", "~1", "~"},
                ok("execute if block ~ ~1 ~ minecraft:stone run scoreboard players add #a o 1").blockCoords());
        assertArrayEquals(new String[]{"10", "64", "-3"},
                ok("data modify storage a:b x set from block 10 64 -3 Items").blockCoords());
        assertArrayEquals(new String[]{"1", "2", "3"},
                ok("execute if data block 1 2 3 Items run data merge storage a:b {x:1b}").blockCoords());
    }

    @Test
    void conditionsAndStoresChain() {
        CommandState.Plan p = ok("execute unless score #a o = #b o store success storage a:b ok byte 1 "
                + "if data storage a:b list[0] run scoreboard players reset #c o");
        assertArrayEquals(new String[]{"#a", "#b", "#c"}, p.holders());
        ok("execute if score #a o matches 1..");
    }

    @Test
    void worldAndEntityCommandsRoute() {
        rejected("scoreboard players add @p perf_cmd 1");
        rejected("scoreboard players add * perf_cmd 1");
        rejected("execute as @e[type=zombie] run scoreboard players add #a o 1");
        rejected("execute positioned 0 64 0 run scoreboard players add #a o 1");
        rejected("data modify entity @s Health set value 1f");
        rejected("data modify storage a:b x set from entity @p Pos");
        rejected("scoreboard objectives add x dummy");
        rejected("scoreboard players list");
        rejected("scoreboard players enable Steve trig");
        rejected("say hi");
        rejected("tp @p 0 0 0");
        rejected("function ns:f");
        rejected("time set day");
        rejected("time query daytime");
        rejected("random value 1..6");
        rejected("random roll 1..6 a:b");
        rejected("random reset a:b");
        rejected("scoreboard players add #a o notanint");
        rejected("execute store result entity @s Health float 1 run scoreboard players get #a o");
        rejected("execute if entity @p run scoreboard players add #a o 1");
        rejected("data modify storage a:b x set value {unbalanced:1");
    }

    @Test
    void tokensKeepQuotedAndBracketedValuesTogether() {
        List<String> t = CommandState.tokens("data merge storage a:b {k:\"x y\",l:[1, 2]} tail");
        assertEquals(List.of("data", "merge", "storage", "a:b", "{k:\"x y\",l:[1, 2]}", "tail"), t);
        assertNull(CommandState.tokens("data merge storage a:b {k:\"x}"));
    }

    @Test
    void holdersOtherThreadsWriteAreNotOwnable() {
        assertTrue(CommandState.holderOwnable("#seq"));
        assertTrue(CommandState.holderOwnable("$timer"));
        assertFalse(CommandState.holderOwnable("@s"));
        assertFalse(CommandState.holderOwnable("*"));
        assertFalse(CommandState.holderOwnable("0d4c1b2a-1111-2222-3333-444455556666"));
        assertFalse(CommandState.holderOwnable(""));
    }

    /** Review I3: every name vanilla's score holder parser takes as a UUID (UUID.fromString) is one. */
    @Test
    void uuidHoldersFollowUuidFromString() {
        for (String h : List.of("+1-2-3-4-5", "1-2-3-4-+5", "+0-0-0-0-0", "1-2-3-4-5", "a-b-c-d-e",
                "0d4c1b2a-1111-2222-3333-444455556666")) {
            assertTrue(CommandState.looksLikeUuid(h), h);
            assertFalse(CommandState.holderOwnable(h), h);
        }
        for (String h : List.of("#seq", "1-2-3-4", "1-2-3-4-5-6", "g-1-2-3-4", "--1-2-3", "1-2-3-4-",
                "0d4c1b2a-1111-2222-3333-4444556666777788889")) {
            boolean vanilla;
            try {
                java.util.UUID.fromString(h);
                vanilla = true;
            } catch (IllegalArgumentException e) {
                vanilla = false;
            }
            assertEquals(vanilla, CommandState.looksLikeUuid(h), h);
        }
    }

    @Test
    void routerTriesCommandStateAfterIslandLocalAndBeforeRouting() throws Exception {
        String src = Files.readString(Path.of(
                "src/main/java/com/axalotl/fabrolia/common/regions/IslandCommands.java"));
        int start = src.indexOf("public static boolean routeCommandBlock(");
        int local = src.indexOf("isIslandLocal(command, sourcePos, rs, d)", start);
        int state = src.indexOf("CommandState.tryIslandInline(command, sourcePos, rs, d, original)", start);
        int routed = src.indexOf("return routeAndPark(rs, owner, inv, original, \"routed command\")", start);
        assertTrue(start > 0 && local > start && state > local && routed > state);
    }
}
