package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.mixin.commands.TimerQueueMixin;
import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import com.mojang.serialization.MapCodec;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.timers.FunctionCallback;
import net.minecraft.world.level.timers.TimerCallback;
import net.minecraft.world.level.timers.TimerQueue;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tick functions of which one looks at what another one does elsewhere run on Main in vanilla's order; all others stay
 * on their islands.
 */
class FunctionOrderRulesTest {

    private static FunctionPlanFixture pack(String... tick) {
        return new FunctionPlanFixture().tag("minecraft:tick", tick);
    }

    private static void main(FunctionPlan plan, String id, String why) {
        FunctionPlan.RootPlan root = root(plan, id);
        assertFalse(root.partitioned(), id + " is partitioned\n" + String.join("\n", plan.describe()));
        assertTrue(root.blocking().contains(why), root.blocking());
    }

    private static void islands(FunctionPlan plan, String... ids) {
        for (String id : ids) assertTrue(root(plan, id).partitioned(), root(plan, id).blocking());
    }

    private static FunctionPlan.RootPlan root(FunctionPlan plan, String id) {
        Identifier key = Identifier.parse(id);
        for (FunctionPlan.RootPlan root : plan.tickRoots) if (root.id().equals(key)) return root;
        return plan.loops.get(key);
    }

    /** The usual right-click detection. Main's reset came before the islands' detection: every other click got lost. */
    @Test
    void aDetectionAndItsResetStayTogether() {
        FunctionPlan plan = pack("p:detect", "p:other", "p:reset")
                .function("p:detect", "execute as @a[scores={used=1..}] run scoreboard players add @s hits 1")
                .function("p:other", "execute as @a[scores={jump=1..}] run scoreboard players add @s jumps 1")
                .function("p:reset", "scoreboard players set @a used 0").plan();
        main(plan, "p:detect", "p:detect:1: reads score used, which is written by p:reset");
        islands(plan, "p:other");
    }

    /** The same with a helper entity that the pack finds by its UUID (the marker of the click is on another island). */
    @Test
    void aHelperEntityFoundByItsUuidIsNoPlayer() {
        for (String helper : new String[]{"b5-0-0-0-1", "@e[type=marker,tag=hub,limit=1]"}) {
            FunctionPlan plan = pack("p:click", "p:other")
                    .function("p:click",
                            "execute as @a[scores={use=1..}] run data modify entity " + helper + " data.n set value 1b",
                            "execute as @e[type=marker,nbt={data:{n:1b}}] run scoreboard players add @s hits 1",
                            "execute as @e[type=marker] run data remove entity @s data.n")
                    .function("p:other", "execute as @e[type=pig,nbt={Saddle:1b}] run scoreboard players add @s ridden 1")
                    .function("p:load", "summon marker 0 0 0 {UUID:[I;181,0,0,1],Tags:[\"hub\"]}").plan();
            main(plan, "p:click", "data of minecraft:marker");
            islands(plan, "p:other");
        }
    }

    private static FunctionPlan oneLine(String line, String... function) {
        return pack("p:t").function("p:t", line).function("p:f", function).plan();
    }

    /** All players start the game together: the first island's start must not answer the question for the others. */
    @Test
    void theConditionsOfALineAreAskedForAllBeforeItsCommandRuns() {
        main(oneLine("execute as @a unless score #game state matches 1 run function p:f",
                "tag @s add playing", "scoreboard players set #game state 1"), "p:t",
                "p:t:1: its condition reads fake player #game state, which is written by its command");
        main(oneLine("execute if score #bell n matches 1 as @a run function p:f",
                "scoreboard players add @s rung 1", "scoreboard players set #bell n 0"), "p:t",
                "its condition reads fake player #bell n");
        main(oneLine("execute as @e[type=marker] unless entity @e[tag=first] run tag @s add first"), "p:t",
                "its condition reads tag first");
        main(oneLine("execute as @a[tag=ready] run function p:f", "xp add @s 1 points", "tag @a remove ready"), "p:t",
                "its command writes tag ready, which is read by its condition");
        main(oneLine("execute as @a if block 0 64 0 lever[powered=true] run function p:f",
                "give @s stone", "setblock 0 64 0 lever[powered=false]"), "p:t", "blocks");
        main(oneLine("execute as @a if score #n x matches 0 store result score #n x run data get entity @s Health"), "p:t",
                "its condition reads fake player #n x");
    }

    /** Vanilla also takes one condition for all before the next one, and `if function` can change something. */
    @Test
    void aConditionThatChangesWhatAnotherOneAsksIsAskedForAllFirst() {
        main(oneLine("execute as @a[scores={use=1..}] unless score #lock n matches 1 if function p:f run say first",
                "scoreboard players set #lock n 1", "return 1"), "p:t", "fake player #lock n, which is read by its conditions");
        main(oneLine("execute as @a at @s unless entity @e[type=marker] summon marker run data modify entity @s data.n set value 1b"),
                "p:t", "existence of minecraft:marker, which is written by its conditions");
        main(oneLine("execute as @a if block 0 64 0 stone if function p:f run say first", "setblock 0 64 0 dirt", "return 1"),
                "p:t", "blocks");
        islands(oneLine("execute as @a if function p:f run say ready", "scoreboard players add @s asked 1", "return 1"), "p:t");
        // One and the same condition runs for one player after the other, as a command does.
        islands(oneLine("execute as @a if function p:f run say ready", "scoreboard players add #n asked 1", "return 1"), "p:t");
        main(pack("p:t").function("p:t", "execute as @a if function p:f run function p:g")
                .function("p:f", "execute if entity @s[tag=red] run setblock 0 64 0 red_wool", "return 1")
                .function("p:g", "execute if block 0 64 0 red_wool run tag @s add won").plan(), "p:t", "blocks");
    }

    /** The usual check for an arrow that hit. A match depends on what it names, not on the whole entity. */
    @Test
    void aMatchedCompoundReadsWhatItNames() {
        for (String match : new String[]{"inGround", "{inGround:1b}", "{Tags:[\"hit\"]}"}) {
            FunctionPlan plan = pack("p:t", "p:o")
                    .function("p:t", "execute as @e[type=arrow] if data entity @s " + match + " run kill @s")
                    .function("p:o", "tag @a remove hit").plan();
            if (match.contains("Tags")) main(plan, "p:t", "reads any tag, which is written by p:o");
            else islands(plan, "p:t");
        }
    }

    /** `tp @s` of an NPC does not move the player it looks at. */
    @Test
    void aTagThatNoPlayerGetsMeansNoPlayer() {
        String look = "execute as @e[tag=npc] at @s facing entity @p feet run tp @s ~ ~ ~ ~ ~";
        islands(oneLine(look), "p:t");
        islands(oneLine("execute as @e[tag=bullet] unless entity @a run kill @s"), "p:t");
        islands(oneLine("execute as @e[type=!player,tag=npc] unless entity @a run kill @s"), "p:t");
        islands(oneLine("execute as @e[type=!minecraft:player] unless entity @a run kill @s"), "p:t");
        islands(oneLine(look, "tag @e[type=villager,limit=1] add npc", "tag @a remove npc"), "p:t");
        islands(pack("p:t").function("p:t", look).function("p:f", "tag @s add npc")
                .function("p:new", "execute as @e[type=villager,tag=!npc] run function p:f").plan(), "p:t");
        main(oneLine(look, "tag @s add npc"), "p:t", "position of minecraft:player, which is written by its command");
        main(oneLine(look, "tag @p add npc"), "p:t", "position of minecraft:player");
        main(oneLine("execute as @e[tag=!npc] at @s facing entity @p feet run tp @s ~ ~ ~ ~ ~"), "p:t", "position of");
        main(oneLine("execute as @e[tag=minion] unless entity @e[tag=boss] run kill @s"), "p:t", "existence of !minecraft:player");
    }

    /** Only the text of a macro tells which tags it gives, and to whom. */
    @Test
    void aPlayerMayGetATagFromAMacro() {
        String look = "execute as @e[tag=npc] at @s facing entity @p feet run tp @s ~ ~ ~ ~ ~", moves = "position of minecraft:player";
        for (String line : new String[]{"$tag $(who) add npc", "$tag @s add $(what)", "$$(anything)", "$execute as @a run $(anything)",
                "$execute as $(who) run tag @s add npc", "$tag @a[tag=$(a)] add npc"}) {
            main(oneLine(look, line), "p:t", moves);
        }
        for (String line : new String[]{"$tag $(who) add other", "$tag $(who) remove npc", "$tag @e[type=pig,name=$(n)] add npc", "$say $(anything)"}) {
            islands(oneLine(look, line), "p:t");
        }
        String[] calls = {"$say $(x)", "$execute as $(who) run function p:f", "$function p:$(name)", "$function $(any)", "$function #p:$(any)"};
        for (String call : calls) {
            FunctionPlan plan = pack("p:t").function("p:t", look).function("p:f", "tag @s add npc").function("p:m", call)
                    .function("p:new", "execute as @e[type=villager,tag=!npc] run function p:f").plan();
            if (call.equals(calls[0])) islands(plan, "p:t");
            else main(plan, "p:t", moves);
        }
        islands(pack("p:t").function("p:t", look).function("p:f", "$tag @s add $(what)")
                .function("p:new", "execute as @e[type=villager,tag=!npc] run function p:f {what:npc}").plan(), "p:t");
    }

    /** Nothing but each other calls them: a player starts one of them by hand. */
    @Test
    void aPlayerMayGetATagFromFunctionsThatCallEachOther() {
        main(pack("p:t").function("p:t", "execute as @e[tag=npc] at @s facing entity @p feet run tp @s ~ ~ ~ ~ ~")
                .function("p:a", "tag @s add npc", "function p:b").function("p:b", "function p:a").plan(), "p:t",
                "position of minecraft:player");
    }

    /** The merged data may bring tags and a team along. */
    @Test
    void theWholeDataOfAnEntityHoldsItsTagsAndItsTeam() {
        for (String found : new String[]{"tag=hit", "team=red"}) {
            main(pack("p:t").function("p:t",
                    "execute as @a[scores={use=1..}] run data modify entity @e[type=marker,tag=hub,limit=1] {} merge from storage p:s d",
                    "execute as @e[type=marker," + found + "] run scoreboard players add @s hits 1").plan(), "p:t", "which is read by");
        }
    }

    @Test
    void aLineThatLeavesItsOwnConditionsAloneStaysOnTheIslands() {
        for (FunctionPlan plan : new FunctionPlan[]{
                oneLine("execute as @a[scores={use=1..}] run scoreboard players set @s use 0"),
                oneLine("execute as @e[type=pig] run scoreboard players add #pigs count 1"),
                oneLine("execute as @a if score #game state matches 1 run function p:f", "scoreboard players add @s time 1"),
                oneLine("execute as @e[type=cow] at @s if block ~ ~-1 ~ stone run setblock 0 70 0 dirt"),
                oneLine("execute as @e[type=cow] at @s if block 0 70 0 stone run setblock ~ ~-1 ~ dirt"),
                oneLine("execute as @e[type=cow] at @s unless entity @e[type=marker,distance=..20] run summon marker")}) {
            islands(plan, "p:t");
        }
    }

    @Test
    void aStorageIsTheSameWithAndWithoutItsNamespace() {
        FunctionPlan plan = pack("p:click", "p:see")
                .function("p:click", "execute as @a[scores={use=1..}] run data modify storage minecraft:s n set value 1b")
                .function("p:see", "execute if data storage s n run say hit", "data remove storage s n").plan();
        main(plan, "p:click", "storage minecraft:s");
    }

    @Test
    void aCounterOfAllPlayersIsCountedAndReadInOneGo() {
        FunctionPlan plan = pack("p:zero", "p:count", "p:report")
                .function("p:zero", "scoreboard players set #online n 0")
                .function("p:count", "execute as @a run scoreboard players add #online n 1")
                .function("p:report", "execute if score #online n matches 0 run say nobody is here").plan();
        main(plan, "p:count", "fake player #online n");
    }

    @Test
    void whatOnePlayerDoesToAllOthersReachesTheNextLine() {
        FunctionPlan plan = pack("p:alarm", "p:near")
                .function("p:alarm",
                        "execute as @a[scores={bell=1..}] run scoreboard players set @a alarm 1",
                        "execute as @a[scores={alarm=1}] run scoreboard players add @s seen 1")
                .function("p:near",
                        "execute as @a[scores={bell=1..}] at @s run tag @e[distance=..64] add heard",
                        "execute as @e[tag=heard] run tag @s remove heard").plan();
        main(plan, "p:alarm", "p:alarm:1: writes score alarm, which is read by p:alarm:2");
        islands(plan, "p:near");
    }

    @Test
    void aFlagSharedByTheLinesOfAllIslandsKeepsThemInOrder() {
        FunctionPlan plan = pack("p:flag")
                .function("p:flag",
                        "execute as @e[type=marker,tag=boss] run scoreboard players set #boss alive 1",
                        "execute if score #boss alive matches 1 as @a run scoreboard players add @s fight 1").plan();
        main(plan, "p:flag", "fake player #boss alive");
    }

    @Test
    void aClockOnMainAndWhoeverReadsIt() {
        FunctionPlan plan = pack("p:clock", "p:pay")
                .function("p:clock", "scoreboard players add #t timer 1",
                        "execute if score #t timer matches 20.. run scoreboard players set #t timer 0")
                .function("p:pay", "execute if score #t timer matches 0 as @a run scoreboard players add @s coins 1").plan();
        main(plan, "p:pay", "p:pay:1: reads fake player #t timer, which is written by p:clock");
    }

    @Test
    void anEmptyScoreSourceLeavesTheOldValueForTheNextCommand() {
        FunctionPlan plan = pack("p:write", "p:read")
                .function("p:write", "execute as @e[type=marker] run scoreboard players set #tmp n 1")
                .function("p:read", "scoreboard players operation #tmp n = @e[type=pig,tag=absent] n",
                        "scoreboard players operation #seen n = #tmp n").plan();
        main(plan, "p:write", "fake player #tmp n");
    }

    /** What a function sets itself before it reads it hangs on no order. */
    @Test
    void scratchScoresTieNothingTogether() {
        FunctionPlanFixture f = pack("p:a", "p:b", "p:c")
                .function("p:a", "execute as @a[scores={x=1..}] run function p:a1")
                .function("p:a1", "execute store result score #tmp calc run data get entity @s XpLevel",
                        "execute if score #tmp calc matches 5.. run scoreboard players set @s a 1")
                .function("p:b", "execute as @e[type=cow] run function p:b1")
                .function("p:b1", "scoreboard players set #tmp calc 4", "function p:b2")
                .function("p:b2", "scoreboard players operation @s b += #tmp calc")
                .function("p:c", "scoreboard players operation #tmp calc = #base calc",
                        "scoreboard players add #tmp calc 1");
        islands(f.plan(), "p:a", "p:b");

        f.function("p:b2", "scoreboard players operation @s b += #tmp calc").tag("minecraft:load", "p:b2");
        main(f.plan(), "p:a", "fake player #tmp calc");
    }

    @Test
    void whatStaysOnTheIslandStaysThere() {
        FunctionPlan plan = pack("p:spawn", "p:push", "p:time")
                .function("p:spawn",
                        "execute as @e[type=item,tag=src,tag=!done] at @s run summon item ~ ~1 ~ {Tags:[\"new\"]}",
                        "execute as @e[type=item,tag=src,tag=!done] run tag @s add done",
                        "execute as @e[type=item,tag=new,tag=!init] run tag @s add init")
                .function("p:push", "execute as @a at @s as @e[type=armor_stand,distance=..8] at @s run tp @s ~ ~ ~1")
                .function("p:time", "execute if entity @a run time set noon").plan();
        islands(plan, "p:spawn", "p:push");
    }

    @Test
    void aFarSummonIsSeenByTheLinesThatLookForIt() {
        FunctionPlan plan = pack("p:far")
                .function("p:far",
                        "execute as @a[scores={go=1..}] run summon marker 0 100 0 {Tags:[\"new\"]}",
                        "execute as @e[type=marker,tag=new] run tag @s add init").plan();
        main(plan, "p:far", "p:far:1: writes existence of minecraft:marker");
    }

    /** A grant runs the advancement's reward function on the spot. */
    @Test
    void aGrantDoesWhatItsRewardFunctionDoes() {
        FunctionPlanFixture f = pack("p:win", "p:start", "p:show")
                .advancement("p:first").advancement("p:second").advancement("p:third")
                .function("p:win", "execute as @a[scores={goal=1..}] run advancement grant @s only p:first")
                .function("p:start", "execute as @a[scores={go=1..}] run advancement grant @s only p:second",
                        "execute as @a[scores={go=0}] run advancement revoke @s only p:third")
                .function("p:show", "execute if score #winners n matches 1.. run say somebody has won")
                .function("p:count", "scoreboard players add #winners n 1")
                .reward("p:first", "p:count").reward("p:third", "p:count");
        main(f.plan(), "p:win", "p:win:1: writes fake player #winners n, which is read by p:show");
        islands(f.plan(), "p:start");

        f.function("p:start", "execute as @a[scores={go=1..}] run advancement grant @s everything");
        main(f.plan(), "p:start", "fake player #winners n");
    }

    @Test
    void aMacroMayChangeWhoMatchesOnOtherIslands() {
        FunctionPlan plan = pack("p:run")
                .function("p:run", "execute as @e[tag=ready] run function p:consume {t:\"done\"}")
                .function("p:consume", "$tag @s add $(t)", "tag @e[tag=ready] remove ready").plan();
        assertFalse(root(plan, "p:run").partitioned(), "select all subjects before the macro removes ready");
        FunctionPlan adds = oneLine("execute as @a[scores={use=1..}] run function p:f {n:1}",
                "$scoreboard players set @a use $(n)");
        assertFalse(root(adds, "p:t").partitioned(), "a player becoming eligible must not join the fork");
    }

    @Test
    void nobodyLooksIntoAMacro() {
        FunctionPlan plan = pack("p:run", "p:own")
                .function("p:run", "function p:macro {n:\"x\"}")
                .function("p:macro", "$say $(n)")
                .function("p:own", "execute as @a run scoreboard players add @s x 1").plan();
        main(plan, "p:own", "p:run");
    }

    /** Two functions that schedule each other for the next tick run every tick, too. */
    @Test
    void functionsOfEveryTickAreFoundThroughSchedule() {
        FunctionPlan plan = pack("p:detect", "p:slow")
                .function("p:detect", "execute as @a[scores={used=1..}] run scoreboard players add @s hits 1")
                .function("p:slow", "execute as @a[scores={died=1..}] run scoreboard players add @s deaths 1")
                .tag("minecraft:load", "p:ping")
                .function("p:ping", "scoreboard players set @a used 0", "schedule function p:pong 1t")
                .function("p:pong", "schedule function p:ping 1t")
                .function("p:second", "scoreboard players set @a died 0", "schedule function p:second 1s")
                .function("p:minute", "say a minute", "schedule function p:minute 60s")
                .function("p:start", "schedule function #p:group 5s", "schedule function start 5s")
                .function("start", "say hello").tag("p:group", "p:minute", "p:second").plan();
        main(plan, "p:detect", "reads score used, which is written by p:ping");
        islands(plan, "p:slow");
        assertTrue(plan.looseTimer(Identifier.parse("p:minute"), false));
        assertTrue(plan.looseTimer(Identifier.parse("minecraft:start"), false));
        assertFalse(plan.looseTimer(Identifier.parse("p:second"), false), "it resets what the tick function has to find first");
        assertFalse(plan.looseTimer(Identifier.parse("p:group"), true));
        assertFalse(plan.looseTimer(Identifier.parse("p:unknown"), false));
        assertTrue(plan.notes.contains("Scheduled functions that must follow the tick functions (all of these run on Main"
                + " in their ticks): p:second, #p:group"), String.join("\n", plan.notes));
    }

    @Test
    void twoDueEventsForTheSameLoopNeedTwoExecutionsOnMain() throws Exception {
        FunctionPlan plan = new FunctionPlanFixture()
                .function("p:count", "execute as @a run scoreboard players add @s n 1", "schedule function p:count 1t")
                .function("p:clear", "scoreboard players set @a n 0", "schedule function p:clear 1t").plan();
        islands(plan, "p:count");
        TimerQueue<MinecraftServer> queue = new TimerQueue<>();
        TimerQueueMixin<MinecraftServer> timers = new TimerQueueMixin<>() {};
        TestUnsafe.set(TimerQueueMixin.class, timers, "queue", TestUnsafe.get(TimerQueue.class, queue, "queue"));
        queue.schedule("first", 2, new FunctionCallback(Identifier.parse("p:count")));
        queue.schedule("future", 3, new FunctionCallback(Identifier.parse("p:count")));
        assertFalse(timers.fabrolia$orderedFunctionDue(plan, 2));
        queue.schedule("second", 2, new FunctionCallback(Identifier.parse("p:count")));
        assertTrue(timers.fabrolia$orderedFunctionDue(plan, 2));
    }

    @Test
    void aDueForeignCallbackCanCallADormantWriter() throws Exception {
        FunctionPlan plan = pack("p:read")
                .function("p:read", "execute as @a[scores={used=1..}] run tag @s add found")
                .function("p:clear", "scoreboard players set @a used 0", "schedule function p:clear 1t").plan();
        islands(plan, "p:read");
        TimerQueue<MinecraftServer> queue = new TimerQueue<>();
        TimerQueueMixin<MinecraftServer> timers = new TimerQueueMixin<>() {};
        TestUnsafe.set(TimerQueueMixin.class, timers, "queue", TestUnsafe.get(TimerQueue.class, queue, "queue"));
        queue.schedule("external", 2, new TimerCallback<>() {
            @Override public void handle(MinecraftServer server, TimerQueue<MinecraftServer> timers, long time) {
                new FunctionCallback(Identifier.parse("p:clear")).handle(server, timers, time);
            }
            @Override public MapCodec<? extends TimerCallback<MinecraftServer>> codec() {
                return MapCodec.unit(this);
            }
        });
        assertFalse(timers.fabrolia$orderedFunctionDue(plan, 1));
        assertTrue(timers.fabrolia$orderedFunctionDue(plan, 2));
    }

    @Test
    void aDormantWritersOwnRearmDoesNotMakeItLive() {
        FunctionPlanFixture f = pack("p:read")
                .function("p:read", "execute as @a[scores={used=1..}] run tag @s add found")
                .function("p:clear", "scoreboard players set @a used 0", "schedule function p:clear 1t");
        FunctionPlan idle = f.plan();
        islands(idle, "p:read");
        assertFalse(idle.looseTimer(Identifier.parse("p:clear"), false));
        main(f.enchantmentFunction("p:clear", "mainhand").plan(), "p:read", "p:clear");
    }

    @Test
    void aManualStartOrdersTheWriterOnlyWhenItsTimerCanFire() throws Exception {
        FunctionPlanFixture f = pack("p:read")
                .function("p:read", "execute as @a at @s if block ~ ~ ~ stone run tag @s add seen")
                .function("p:start", "function #p:debug")
                .tag("p:debug", "p:arm")
                .function("p:arm", "schedule function p:write 1t")
                .function("p:write", "setblock 0 70 0 air", "schedule function p:write 10t");
        FunctionPlan plan = f.plan();
        islands(plan, "p:read");
        TimerQueue<MinecraftServer> queue = new TimerQueue<>();
        TimerQueueMixin<MinecraftServer> timers = new TimerQueueMixin<>() {};
        TestUnsafe.set(TimerQueueMixin.class, timers, "queue", TestUnsafe.get(TimerQueue.class, queue, "queue"));
        assertFalse(timers.fabrolia$orderedFunctionDue(plan, 1));
        queue.schedule("p:write", 2, new FunctionCallback(Identifier.parse("p:write")));
        assertFalse(timers.fabrolia$orderedFunctionDue(plan, 1));
        assertTrue(timers.fabrolia$orderedFunctionDue(plan, 2));
        assertTrue(timers.fabrolia$orderedFunctionDue(f.plan(), 2), "still ordered after reload");
        queue.remove("p:write");
        assertFalse(timers.fabrolia$orderedFunctionDue(plan, 2));
        main(f.reward("p:start").plan(), "p:read", "p:write");
    }

    @Test
    void aDormantLoopDoesNotFenceAnIndependentDueLoop() throws Exception {
        FunctionPlan plan = new FunctionPlanFixture()
                .function("p:d", "execute as @e[type=marker] run tag @s add ready", "schedule function p:d 1t")
                .function("p:e", "execute as @a run scoreboard players add @s hits 1", "schedule function p:e 1t")
                .function("p:read", "execute if entity @e[type=marker,tag=ready] run say ready")
                .function("p:start", "schedule function p:d 3t", "schedule function p:e 2t",
                        "schedule function p:read 2t").plan();
        islands(plan, "p:d", "p:e");
        TimerQueue<MinecraftServer> queue = new TimerQueue<>();
        TimerQueueMixin<MinecraftServer> timers = new TimerQueueMixin<>() {};
        TestUnsafe.set(TimerQueueMixin.class, timers, "queue", TestUnsafe.get(TimerQueue.class, queue, "queue"));
        queue.schedule("p:e", 2, new FunctionCallback(Identifier.parse("p:e")));
        queue.schedule("p:read", 2, new FunctionCallback(Identifier.parse("p:read")));
        queue.schedule("p:d", 3, new FunctionCallback(Identifier.parse("p:d")));
        assertFalse(timers.fabrolia$orderedFunctionDue(plan, 2), "the timer reads only the dormant loop's tag");
        assertTrue(timers.fabrolia$orderedFunctionDue(plan, 3), "both the tag writer and reader are now due");
    }

    @Test
    void aScheduledReaderMustFollowTheLoopEvenWithoutATickTag() {
        FunctionPlan plan = new FunctionPlanFixture()
                .function("p:loop", "execute as @e[type=marker] run tag @s add ready", "schedule function p:loop 1t")
                .function("p:read", "execute if entity @e[type=marker,tag=ready] run say ready")
                .function("p:other", "scoreboard players add #independent n 1")
                .function("p:start", "schedule function p:loop 2t", "schedule function p:read 2t",
                        "schedule function p:other 2t").plan();
        islands(plan, "p:loop");
        assertFalse(plan.looseTimer(Identifier.parse("p:read"), false));
        assertTrue(plan.looseTimer(Identifier.parse("p:other"), false));
    }

    @Test
    void loopsOfEveryTickFollowTheSameRules() {
        FunctionPlan plan = pack("p:reset")
                .function("p:reset", "scoreboard players set @a used 0")
                .function("p:loop", "execute as @a[scores={used=1..}] run scoreboard players add @s hits 1",
                        "schedule function p:loop 1t")
                .function("p:free", "execute as @a[scores={jump=1..}] run scoreboard players add @s jumps 1",
                        "schedule function p:free 1t").plan();
        main(plan, "p:loop", "p:reset");
        islands(plan, "p:free");
        assertTrue(plan.looseTimer(Identifier.parse("p:free"), false), "a loop of the islands is no timer of Main");
    }
}
