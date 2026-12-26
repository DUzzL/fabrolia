package com.axalotl.fabrolia.common.regions;

import net.minecraft.resources.Identifier;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What commands read and write; {@code !} marks what lies beyond the island of the entity they run for. */
class FunctionFootprintsTest {

    private static String cow(String command) {
        return of("execute as @e[type=cow] at @s run " + command);
    }

    /** One line of a tick function, without the selector that finds its entities. */
    private static String of(String line) {
        FunctionPlanFixture f = new FunctionPlanFixture()
                .function("p:line", line)
                .function("p:callee", "scoreboard players add @s x 1")
                .function("p:macro", "$say $(n)")
                .function("p:helpers",
                        "summon marker 0 0 0 {UUID:[I;181,0,0,1]}",
                        "execute in the_nether run summon item_display 0 0 0 {Passengers:[{id:\"text_display\",UUID:[I;181,0,0,2]}]}",
                        "summon armor_stand 0 0 0 {UUID:[I;181,0,0,3]}")
                .function("p:others", "summon marker 0 0 0 {UUID:[I;181,0,0,1]}", "summon marker 0 0 0 {UUID:[I;181,0,0,3]}")
                .predicate("p:sneaks", """
                        {"type":"minecraft:entity_properties","entity":"this","predicate":{"flags":{"is_sneaking":true}}}""")
                .advancement("p:adv").lootTable("p:loot")
                .tag("p:group", "p:callee");
        FunctionIR.Line ir = f.ir(Identifier.parse("p:line")).lines().getFirst();
        FunctionFootprint touched = new FunctionFootprints(f).of(ir, 0).whole();
        touched.reads.remove(new FunctionFootprint.Key(FunctionFootprint.EXISTENCE, "minecraft:cow"));
        touched.reads.remove(new FunctionFootprint.Key(FunctionFootprint.POSITION, "minecraft:cow"));
        return "reads " + list(touched.reads, touched.farReads) + " writes " + list(touched.writes, touched.farWrites);
    }

    private static Set<String> list(Set<FunctionFootprint.Key> all, Set<FunctionFootprint.Key> far) {
        Set<String> out = new TreeSet<>();
        for (FunctionFootprint.Key key : all) out.add((far.contains(key) ? "!" : "") + key);
        return out;
    }

    @Test
    void scoresOfTheEntityOfOthersAndOfNobody() {
        assertEquals("reads [score x] writes [score x]", cow("scoreboard players add @s x 1"));
        assertEquals("reads [] writes [score x]", cow("scoreboard players set @s x 1"));
        assertEquals("reads [!existence of minecraft:player, !score x] writes [!score x]", cow("scoreboard players add @a x 1"));
        assertEquals("reads [] writes [!fake player #a x]", cow("scoreboard players set #a x 1"));
        assertEquals("reads [!fake player Steve x, !score x] writes [!fake player Steve x, !score x]",
                cow("scoreboard players remove Steve x 1"));
        assertEquals("reads [!fake player #b y] writes [score x]", cow("scoreboard players operation @s x = #b y"));
        assertEquals("reads [!fake player #b y, score x] writes [!fake player #b y, score x]",
                cow("scoreboard players operation @s x >< #b y"));
        assertEquals("reads [] writes [!any fake player, !score x]", cow("scoreboard players reset * x"));
        assertEquals("reads [!fake player #a x, !fake player #b y] writes [score z]",
                cow("execute if score #a x < #b y run scoreboard players set @s z 1"));
        assertEquals("reads [data of minecraft:cow] writes [score z]",
                cow("execute store result score @s z run data get entity @s InLove"));
    }

    @Test
    void entitiesNearAndFar() {
        int cellBlocks = 16 << RegionGrid.DEFAULT_SHIFT;
        assertEquals("reads [existence of minecraft:pig, position of minecraft:pig] writes [tag a]",
                cow("tag @e[type=pig,distance=.." + cellBlocks + "] add a"));
        assertEquals("reads [!existence of minecraft:pig, !position of minecraft:pig] writes [!tag a]",
                cow("tag @e[type=pig,distance=.." + (cellBlocks + 1) + "] add a"));
        assertEquals("reads [!existence of minecraft:pig, !position of minecraft:pig] writes [!tag a]",
                cow("execute in the_nether run tag @e[type=pig,distance=..5] add a"));
        assertEquals("reads [any existence of, any position of] writes [tag a]", cow("tag @e[dx=1,dy=300,dz=1] add a"));
        assertEquals("reads [!any existence of, !any position of] writes [!tag a]", cow("tag @e[x=0,dx=1] add a"));
        assertEquals("reads [any team, existence of minecraft:player, position of minecraft:player] writes [tag a]",
                cow("tag @p[distance=..9,team=red] add a"));
        assertEquals("reads [] writes [existence of minecraft:pig]", cow("summon pig ~ ~200 ~1"));
        assertEquals("reads [] writes [!existence of minecraft:pig]", cow("summon pig 0 0 0"));
        assertEquals("reads [] writes [any existence of]", cow("summon pig ~ ~ ~ {Passengers:[{id:cow}]}"));
        assertEquals("reads [] writes [existence of minecraft:cow, health of minecraft:cow]", cow("kill @s"));
        assertEquals("reads [] writes [position of minecraft:cow]", cow("tp @s ~ ~ ~5000"));
        assertEquals("reads [] writes [position of minecraft:cow]", cow("teleport @s ~ ~ ~5000"));
        assertEquals("reads [data of minecraft:cow] writes [tag a]",
                cow("execute on passengers run tag @s add a"));
        assertEquals("reads [data of minecraft:cow] writes [!tag a]",
                cow("execute on owner run tag @s add a"));
    }

    /** A name is a player's. A UUID is anybody's, or that of the one entity a function summons with it. */
    @Test
    void entitiesByNameAndByUuid() {
        assertEquals("reads [!existence of minecraft:player] writes [!data of minecraft:player]",
                cow("data merge entity Steve {Foo:1b}"));
        assertEquals("reads [!any existence of] writes [!any data of]", cow("data merge entity 7-0-0-0-1 {Foo:1b}"));
        assertEquals("reads [!any existence of] writes [!any data of]",
                cow("data merge entity \"00000007-0000-0000-0000-000000000001\" {Foo:1b}"));
        assertEquals("reads [!existence of minecraft:marker] writes [!data of minecraft:marker]",
                cow("data merge entity b5-0-0-0-1 {Foo:1b}"));
        assertEquals("reads [!existence of minecraft:text_display] writes [!data of minecraft:text_display]",
                cow("data merge entity b5-0-0-0-2 {Foo:1b}"));
        assertEquals("reads [!any existence of] writes [!any data of]", cow("data merge entity b5-0-0-0-3 {Foo:1b}"),
                "two functions summon different ones");
        assertEquals("reads [!fake player b5-0-0-0-1 x, !score x] writes [!fake player b5-0-0-0-1 x, !score x]",
                cow("scoreboard players add b5-0-0-0-1 x 1"));
    }

    @Test
    void oneIdHasOneSpelling() {
        assertEquals("reads [] writes [!storage minecraft:s]", cow("data merge storage s {a:1}"));
        assertEquals("reads [!storage minecraft:s] writes [score x]",
                cow("execute if data storage :s a run scoreboard players set @s x 1"));
        assertEquals("reads [!storage minecraft:s] writes []", cow("tellraw @s {storage:\"s\",nbt:\"a\"}"));
        assertEquals("reads [!advancement minecraft:a, !existence of minecraft:player] writes [!tag b]",
                cow("tag @a[advancements={a=true}] add b"));
        FunctionEffects effects = new FunctionEffects();
        effects.write("storage:s");
        effects.write("adv:a");
        effects.write("adv:*");
        effects.write("tag:a");
        assertEquals(Set.of("storage:minecraft:s", "adv:minecraft:a", "adv:*", "tag:a"), effects.writes);
    }

    @Test
    void blocksAndTheWorld() {
        assertEquals("reads [any blocks] writes [any blocks]", cow("execute if block ~ ~-1 ~ stone run setblock ~ ~ ~ dirt"));
        assertEquals("reads [] writes [any blocks, existence of minecraft:item]", cow("setblock ~ ~ ~ dirt destroy"));
        assertEquals("reads [] writes [!any blocks]", cow("fill ~ ~ ~ 0 0 0 dirt"));
        assertEquals("reads [] writes [!world time]", cow("time set noon"));
        assertEquals("reads [!world time] writes []", cow("time query time"));
        assertEquals("reads [] writes [!world weather]", cow("weather clear"));
        assertEquals("reads [] writes []", cow("say hello"));
        assertEquals("reads [] writes []", cow("particle flame ~ ~ ~"));
    }

    @Test
    void dataInventoriesAndTexts() {
        assertEquals("reads [!storage p:s] writes [any tag, data of minecraft:cow]",
                cow("data modify entity @s Tags append from storage p:s name"));
        assertEquals("reads [] writes [!storage p:s]", cow("data merge storage p:s {a:1}"));
        assertEquals("reads [] writes [any team, data of minecraft:cow]", cow("data merge entity @s {Team:red}"));
        assertEquals("reads [data of minecraft:cow] writes [!storage p:s]",
                cow("execute store result storage p:s x int 1 run data get entity @s Pos[0]"));
        assertEquals("reads [] writes [inventory of minecraft:cow]", cow("item replace entity @s weapon with stone"));
        assertEquals("reads [] writes [any blocks]", cow("item replace block ~ ~ ~ container.0 with stone"));
        assertEquals("reads [!existence of minecraft:player] writes [!inventory of minecraft:player]", cow("give @a stone"));
        assertEquals("reads [] writes [effects of minecraft:cow, health of minecraft:cow]", cow("effect give @s wither 1"));
        assertEquals("reads [!existence of minecraft:player, !fake player #n x, !storage p:s, score y] writes []",
                cow("tellraw @a [{score:{name:\"#n\",objective:\"x\"}},{storage:\"p:s\",nbt:\"a\"},{score:{name:\"@s\",objective:\"y\"}}]"));
        assertEquals("reads [] writes [!existence of minecraft:item]", cow("loot spawn 0 0 0 loot p:loot"));
        assertEquals("reads [any blocks] writes [inventory of minecraft:cow]",
                cow("item replace entity @s weapon from block ~ ~1 ~ container.0"));
        assertEquals("reads [inventory of minecraft:cow] writes [!any blocks]",
                cow("item replace block 0 0 0 container.0 from entity @s weapon"));
        assertEquals("reads [any blocks] writes [score x]",
                cow("execute if data block ~ ~1 ~ Items run scoreboard players set @s x 1"));
        assertEquals("reads [] writes [experience of minecraft:cow]", cow("xp add @s 1"));
    }

    @Test
    void callsPredicatesAndWhatNobodyKnows() {
        assertEquals("reads [score x] writes [score x]", cow("function p:callee"));
        assertEquals("reads [score x] writes [score x]", cow("function #p:group"));
        assertEquals("reads [score x] writes [score x, tag a]", cow("execute if function p:callee run tag @s add a"));
        assertEquals("reads [data of minecraft:cow] writes [tag a]",
                cow("execute if predicate p:sneaks run tag @s add a"));
        assertEquals("reads [!anything] writes [!anything]", cow("function p:macro {n:1}"));
        assertEquals("reads [!anything] writes [!anything]", cow("function p:absent"));
        assertEquals("reads [!anything] writes [!anything]", cow("function p:absent {n:1}"));
    }

    @Test
    void whatConflictsAndWhatDoesNot() {
        FunctionFootprint a = new FunctionFootprint(), b = new FunctionFootprint();
        a.read(true, FunctionFootprint.SCORE, "x");
        b.read(true, FunctionFootprint.SCORE, "x");
        assertNull(a.dependsOn(b, Set.of()), "two readers");
        b.write(true, FunctionFootprint.DATA, "minecraft:cow");
        a.read(false, FunctionFootprint.HEALTH, "*");
        assertEquals("reads any health of, which is written by", a.dependsOn(b, Set.of()));
        assertEquals("reads any health of, which is written by", a.farDependsOn(b, Set.of()));
        assertNull(b.farDependsOn(a, Set.of()), "it does nothing far");
        assertTrue(new FunctionFootprint.Key("*", "*").touches(new FunctionFootprint.Key(FunctionFootprint.TAG, "t")));
    }
}
