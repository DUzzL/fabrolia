package com.axalotl.fabrolia.common.regions;

import net.minecraft.resources.Identifier;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** FIX11 step 3: the command-state verdict of datapack functions (whole call closure). */
class CommandStateFunctionsTest {

    private final LinkedHashMap<Identifier, FunctionIR.Function> pack = new LinkedHashMap<>();

    private void fn(String id, String... lines) {
        define(id, false, lines);
    }

    private void define(String id, boolean macro, String... lines) {
        Identifier key = Identifier.parse(id);
        ArrayList<FunctionIR.Line> out = new ArrayList<>();
        for (int i = 0; i < lines.length; i++) out.add(new FunctionIR.Line(i + 1, lines[i], List.of()));
        pack.put(key, new FunctionIR.Function(key, macro, out));
    }

    private Map<Identifier, CommandStateFunctions.Verdict> verdicts() {
        return CommandStateFunctions.compute(pack.keySet(), pack::get);
    }

    private CommandStateFunctions.Verdict verdict(String id) {
        return verdicts().get(Identifier.parse(id));
    }

    @Test
    void aFunctionOfScoreAndStorageLinesIsCommandState() {
        fn("t:clock",
                "scoreboard players add #t clk 1",
                "execute if score #t clk matches 20.. run scoreboard players set #t clk 0",
                "execute store result storage t:s tick int 1 run scoreboard players get #t clk",
                "data modify storage t:s log append value 1",
                "execute store result score #r clk run random value 1..6 t:seq",
                "execute store result score #gt clk run time query gametime");
        CommandStateFunctions.Verdict v = verdict("t:clock");
        assertTrue(v.ok(), v.reason());
        assertArrayEquals(new String[]{"#t", "#r", "#gt"}, v.holders());
        assertArrayEquals(new String[]{"t:s"}, v.storages());
        assertEquals(2L, v.storageLines());
    }

    @Test
    void nestedCallsTakeTheUnionOfTheirClosure() {
        fn("t:root", "scoreboard players add #a o 1", "function t:mid");
        fn("t:mid", "execute if score #a o matches 5 run function t:leaf");
        fn("t:leaf", "scoreboard players set #b o 0", "data merge storage t:x {k:1b}");
        CommandStateFunctions.Verdict v = verdict("t:root");
        assertTrue(v.ok(), v.reason());
        assertArrayEquals(new String[]{"#a", "#b"}, v.holders());
        assertArrayEquals(new String[]{"t:x"}, v.storages());
        assertEquals(1L, v.storageLines());
    }

    @Test
    void aCallOfANonStateFunctionMakesTheCallerNonState() {
        fn("t:root", "scoreboard players add #a o 1", "function t:mid");
        fn("t:mid", "function t:world");
        fn("t:world", "say hi");
        assertFalse(verdict("t:world").ok());
        assertEquals("L1:say", verdict("t:world").reason());
        assertEquals("calls t:world", verdict("t:mid").reason());
        assertEquals("calls t:mid", verdict("t:root").reason());
    }

    @Test
    void unknownCalleesTagsMacrosAndBlocksAreNotCommandState() {
        fn("t:unknown", "function t:nowhere");
        fn("t:tag", "function #t:all");
        fn("t:macrocall", "function t:leaf {a:1}");
        fn("t:with", "function t:leaf with storage t:s args");
        define("t:macro", true, "$scoreboard players set #a o $(v)");
        fn("t:block", "data modify storage t:s v set from block 0 64 0 Items");
        fn("t:leaf", "scoreboard players add #a o 1");
        Map<Identifier, CommandStateFunctions.Verdict> v = verdicts();
        assertEquals("calls t:nowhere", v.get(Identifier.parse("t:unknown")).reason());
        assertEquals("L1:function-tag", v.get(Identifier.parse("t:tag")).reason());
        assertEquals("L1:function-macro", v.get(Identifier.parse("t:macrocall")).reason());
        assertEquals("L1:function-macro", v.get(Identifier.parse("t:with")).reason());
        assertEquals("macro", v.get(Identifier.parse("t:macro")).reason());
        assertEquals("L1:block", v.get(Identifier.parse("t:block")).reason());
        assertTrue(v.get(Identifier.parse("t:leaf")).ok());
    }

    @Test
    void executeRunFunctionAndReturnAreFunctionLines() {
        fn("t:root",
                "execute if score #a o matches 1 run function t:leaf",
                "execute store result score #r o run function t:leaf",
                "return run scoreboard players get #a o",
                "return 1",
                "return fail");
        fn("t:leaf", "scoreboard players add #a o 1", "return run function t:leaf2");
        fn("t:leaf2", "return 0");
        CommandStateFunctions.Verdict v = verdict("t:root");
        assertTrue(v.ok(), v.reason());
        assertArrayEquals(new String[]{"#a", "#r"}, v.holders());
        fn("t:badreturn", "return run say x");
        assertEquals("L1:say", verdict("t:badreturn").reason());
    }

    @Test
    void recursionWithoutStorageIsCommandStateAndWithStorageIsFenced() {
        fn("t:loop", "scoreboard players remove #n o 1", "execute if score #n o matches 1.. run function t:loop");
        assertTrue(verdict("t:loop").ok(), verdict("t:loop").reason());
        fn("t:even", "execute if score #n o matches 1.. run function t:odd");
        fn("t:odd", "scoreboard players remove #n o 1", "function t:even");
        assertTrue(verdict("t:even").ok());
        assertTrue(verdict("t:odd").ok());
        fn("t:grow", "data modify storage t:s l append value 1", "execute if score #n o matches 1.. run function t:grow");
        assertEquals("storage-loop", verdict("t:grow").reason());
        fn("t:caller", "function t:grow");
        assertEquals("storage-loop", verdict("t:caller").reason());
    }

    @Test
    void storageLinesCountEveryCallSite() {
        fn("t:root", "function t:leaf", "function t:leaf", "execute if data storage t:s x run function t:leaf");
        fn("t:leaf", "data modify storage t:s x set value 1", "data get storage t:t y");
        CommandStateFunctions.Verdict v = verdict("t:root");
        assertTrue(v.ok(), v.reason());
        assertArrayEquals(new String[]{"t:s", "t:t"}, v.storages());
        assertEquals(7L, v.storageLines());
    }

    @Test
    void selectorsAndPlayerFacingCommandsAreNotCommandState() {
        fn("t:sel", "scoreboard players add @s o 1");
        fn("t:as", "execute as @a run function t:leaf");
        fn("t:sched", "schedule function t:leaf 1t");
        fn("t:leaf", "scoreboard players add #a o 1");
        assertEquals("L1:selector", verdict("t:sel").reason());
        assertEquals("L1:execute-as", verdict("t:as").reason());
        assertEquals("L1:schedule", verdict("t:sched").reason());
    }

    @Test
    void entireTickTagRequiresTheExactProvenMainSequence() {
        var fixture = new FunctionPlanFixture()
                .function("t:first", "scoreboard players add #first o 1", "function t:shared")
                .function("t:second", "scoreboard players add #second o 1", "function t:shared")
                .function("t:shared", "scoreboard players add #shared o 1")
                .tag("minecraft:tick", "t:first", "t:second");
        var plan = fixture.plan();
        var first = fixture.fn("t:first");
        var second = fixture.fn("t:second");
        var proof = plan.commandStateTickTag(List.of(first, second));
        assertNotNull(proof);
        assertArrayEquals(new String[]{"#first", "#shared", "#second"}, proof.holders);
        assertNull(plan.commandStateTickTag(List.of(second, first)), "tag order is part of the proof");

        fixture.function("t:second", "scoreboard players add #second o 1", "function t:shared");
        assertNull(plan.commandStateTickTag(List.of(first, fixture.fn("t:second"))),
                "a same-id recompilation does not borrow the old proof");

        fixture.function("t:second", "kill @e[type=minecraft:zombie]");
        assertNull(fixture.plan().commandStateTickTag(List.of(first, fixture.fn("t:second"))),
                "mixed roots that can touch world entities keep the fence");
    }

    @Test
    void storageGrowthInOneRootCanInvalidateTheNextRootsCopyBound() {
        var fixture = new FunctionPlanFixture()
                .function("t:grow", "function t:append")
                .function("t:append", "data modify storage t:s payload append value 1")
                .function("t:read", "data get storage t:s payload")
                .tag("minecraft:tick", "t:grow", "t:read");
        var plan = fixture.plan();
        var grow = fixture.fn("t:grow");
        var read = fixture.fn("t:read");
        assertTrue(plan.commandStateOk(grow));
        assertTrue(plan.commandStateOk(read));
        assertNull(plan.commandStateTickTag(List.of(grow, read)),
                "the tag must fence without relying on the storage's entry-time size");
    }

    @Test
    void singleCommandsKeepRejectingFunctionAndReturn() {
        assertFalse(CommandState.parse("function t:leaf").ok());
        assertEquals("function", CommandState.parse("function t:leaf").reason());
        assertEquals("return", CommandState.parse("return 1").reason());
        assertEquals("function", CommandState.parse("execute if score #a o matches 1 run function t:leaf").reason());
        assertTrue(CommandState.parseLine("function t:leaf").ok());
        assertArrayEquals(new String[]{"t:leaf"}, CommandState.parseLine("function t:leaf").calls());
    }

    @Test
    void storageIdsAreRecordedForEveryStorageForm() {
        assertArrayEquals(new String[]{"a:b"}, CommandState.parse("data get storage a:b x").storages());
        assertArrayEquals(new String[]{"a:b", "c:d"},
                CommandState.parse("data modify storage a:b x set from storage c:d y").storages());
        assertArrayEquals(new String[]{"a:b"},
                CommandState.parse("execute if data storage a:b x run scoreboard players add #a o 1").storages());
        assertArrayEquals(new String[]{"a:b"},
                CommandState.parse("execute store result storage a:b x int 1 run scoreboard players get #a o").storages());
        assertArrayEquals(new String[0], CommandState.parse("scoreboard players add #a o 1").storages());
    }
}
