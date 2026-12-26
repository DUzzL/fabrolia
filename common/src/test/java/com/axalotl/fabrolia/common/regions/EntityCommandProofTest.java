package com.axalotl.fabrolia.common.regions;

import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.ParseBox;
import net.minecraft.commands.ParseContext;
import net.minecraft.commands.arguments.ValidationWrapper;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.world.flag.FeatureFlags;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.function.LongPredicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tiers A1 and A2 of the narrower command fence: the proof of {@link EntityCommandProof}. */
final class EntityCommandProofTest {

    private static ParseBox box;
    private static ParseContext context;

    @BeforeAll
    static void bootstrap() {
        box = FunctionPlanFixture.commandsForTest().parseBox();
        context = new ParseContext.Simple(LevelBasedPermissionSet.GAMEMASTER,
                VanillaRegistries.createWorldLookup(), FeatureFlags.VANILLA_SET,
                ValidationWrapper.Provider.IMMEDIATE);
    }

    private static EntityCommandProof.Shape proof(String command) {
        return EntityCommandProof.parse(box, command, context);
    }

    @Test
    void boundedKillsOfNonLivingTypesAreProven() {
        for (String command : List.of(
                "kill @e[type=minecraft:marker,tag=q1m,x=10,y=64,z=10,distance=..3]",
                "/kill @e[type=marker,distance=..3]",
                "kill @e[type=minecraft:item,dx=4,dy=2,dz=4]",
                "kill @n[type=minecraft:experience_orb,distance=..5]",
                "kill @e[type=minecraft:text_display,name=\"sign\",distance=..2,limit=1,sort=nearest]",
                "kill @e[type=minecraft:interaction,tag=!keep,distance=0..4,x_rotation=-90..90]",
                "kill @e[type=minecraft:area_effect_cloud,distance=..6,sort=furthest,limit=2]")) {
            assertNotNull(proof(command), () -> "should be proven local: " + command);
        }
    }

    @Test
    void everyOtherFormRoutes() {
        for (String command : List.of(
                // living, player or untyped targets
                "kill @e[type=minecraft:zombie,distance=..3]",
                "kill @e[type=minecraft:player,distance=..3]",
                "kill @e[distance=..3]",
                "kill @e[type=!minecraft:marker,distance=..3]",
                "kill @e[type=#minecraft:skeletons,distance=..3]",
                "kill @e[type=minecraft:marker,type=minecraft:item,distance=..3]",
                // no box: the search covers the whole level
                "kill @e[type=minecraft:marker]",
                "kill @e[type=minecraft:marker,distance=3..]",
                "kill @e[type=minecraft:marker,tag=x]",
                // options that read beyond the entity, or differ between check and body
                "kill @e[type=minecraft:marker,distance=..3,scores={a=1}]",
                "kill @e[type=minecraft:marker,distance=..3,team=red]",
                "kill @e[type=minecraft:marker,distance=..3,nbt={Tags:[\"x\"]}]",
                "kill @e[type=minecraft:marker,distance=..3,predicate=minecraft:p]",
                "kill @e[type=minecraft:marker,distance=..3,sort=random]",
                // player, self, name and UUID targets
                "kill @a",
                "kill @p",
                "kill @r",
                "kill @s",
                "kill Steve",
                "kill 0-0-0-0-1",
                "kill",
                // other roots
                "say @e[type=minecraft:marker,distance=..3]",
                "tellraw @a \"x\"",
                // vanilla parse errors fail the same way on both paths; they stay routed
                "kill @e[type=minecraft:marker,distance=..3] extra",
                "kill @e[type=minecraft:nonexistent,distance=..3]")) {
            assertNull(proof(command), () -> "should route: " + command);
        }
    }

    @Test
    void teleportsToALocationAndExecuteChainsAreProven() {
        for (String command : List.of(
                "tp @e[type=minecraft:marker,distance=..3] 1 70 1",
                "tp @e[type=minecraft:marker,distance=..3] 1 70 1 90 0",
                "teleport @e[type=minecraft:item,dx=2,dy=2,dz=2] ~ ~1 ~",
                "teleport @e[type=minecraft:marker,distance=..3] ^ ^ ^1",
                "execute run kill @e[type=minecraft:marker,distance=..1]",
                "execute if block 1 64 1 minecraft:stone run kill @e[type=minecraft:marker,distance=..3]",
                "execute if block 1 64 1 minecraft:chest{Items:[]} run kill @e[type=minecraft:item,distance=..2]",
                "execute unless block ~ ~-1 ~ #minecraft:logs positioned 5 64 5 run tp @e[type=minecraft:marker,distance=..2] ~ ~1 ~",
                "execute positioned ~1 ~ ~ if block ~ ~ ~ minecraft:air run teleport @e[type=minecraft:marker,distance=..1] ~ ~1 ~",
                "execute if block 1 64 1 minecraft:stone if block 2 64 1 minecraft:stone run tp @e[type=minecraft:text_display,tag=t,distance=..2] 3 65 3")) {
            assertNotNull(proof(command), () -> "should be proven local: " + command);
        }
    }

    @Test
    void otherTeleportAndExecuteFormsRoute() {
        for (String command : List.of(
                // entity destination, facing, the executor as target, living targets
                "tp @e[type=minecraft:marker,distance=..3] @e[type=minecraft:item,limit=1]",
                "tp @e[type=minecraft:marker,distance=..3] 1 2 3 facing 0 0 0",
                "tp @e[type=minecraft:marker,distance=..3] 1 2 3 facing entity @p",
                "tp 1 2 3",
                "tp @e[type=minecraft:zombie,distance=..3] 1 2 3",
                "tp @e[type=minecraft:marker] 1 2 3",
                // other execute modifiers and conditions
                "execute positioned as @p run kill @e[type=minecraft:marker,distance=..3]",
                "execute positioned over world_surface run kill @e[type=minecraft:marker,distance=..3]",
                "execute at @p run kill @e[type=minecraft:marker,distance=..3]",
                "execute as @e[type=minecraft:marker,distance=..3] run kill @s",
                "execute in minecraft:the_nether run kill @e[type=minecraft:marker,distance=..3]",
                "execute if entity @e[type=minecraft:marker,distance=..1] run kill @e[type=minecraft:marker,distance=..3]",
                "execute if score #a x matches 1 run kill @e[type=minecraft:marker,distance=..3]",
                "execute store result score #a x run kill @e[type=minecraft:marker,distance=..3]",
                "execute if blocks 0 0 0 1 1 1 2 2 2 all run kill @e[type=minecraft:marker,distance=..3]",
                // no run, other run targets
                "execute if block 0 64 0 minecraft:stone",
                "execute if block 0 64 0 minecraft:stone run say @e[type=minecraft:marker,distance=..3]",
                "execute if block 0 64 0 minecraft:stone run kill @e[type=minecraft:marker]")) {
            assertNull(proof(command), () -> "should route: " + command);
        }
    }

    @Test
    void positionsAreAppliedAsVanillaAppliesThem() {
        RegionGrid grid = new RegionGrid(RegionGrid.DEFAULT_SHIFT);
        int cellBlocks = 16 << grid.shift;
        LongPredicate core = cell -> cell == grid.keyFor(0, 0);
        CommandSourceStack block = source(10.5, 64, 10.5);

        EntityCommandProof.Shape moved = proof(
                "execute positioned ~20 ~ ~ run kill @e[type=minecraft:marker,distance=..3]");
        CommandSourceStack s = EntityCommandProof.positionsLocal(moved, block, grid, core);
        assertNotNull(s);
        assertEquals(new Vec3(30.5, 64, 10.5), s.getPosition(), "positioned moves the source");
        assertEquals(new AABB(27.5, 61, 7.5, 34.5, 68, 14.5), EntityCommandProof.absoluteBox(moved.targets(), s),
                "the selector box is taken around the moved source");

        int inCore = cellBlocks - 8;
        int nextCell = cellBlocks + 2;
        assertNotNull(EntityCommandProof.positionsLocal(proof(
                "execute if block " + inCore + " 64 10 minecraft:stone run kill @e[type=minecraft:marker,distance=..3]"),
                block, grid, core), "a tested block in core");
        assertNull(EntityCommandProof.positionsLocal(proof(
                "execute if block " + nextCell + " 64 10 minecraft:stone run kill @e[type=minecraft:marker,distance=..3]"),
                block, grid, core), "a tested block in the next cell");
        assertNull(EntityCommandProof.positionsLocal(proof(
                "execute positioned " + inCore + " 64 10 unless block ~10 ~ ~ minecraft:air run kill @e[type=minecraft:marker,distance=..1]"),
                block, grid, core), "the test reads the moved source's relative position");

        assertNotNull(EntityCommandProof.positionsLocal(proof(
                "tp @e[type=minecraft:marker,distance=..3] " + (cellBlocks - 3.5) + " 64 10.5"), block, grid, core),
                "destination + reach + margin stays inside the cell");
        assertNull(EntityCommandProof.positionsLocal(proof(
                "tp @e[type=minecraft:marker,distance=..3] " + (cellBlocks - 2.5) + " 64 10.5"), block, grid, core),
                "destination + reach + margin reaches the next cell");
        assertNull(EntityCommandProof.positionsLocal(proof(
                "tp @e[type=minecraft:marker,distance=..3] ~ ~ ~-8"), block, grid, core),
                "a relative destination resolves against the source");
    }

    @Test
    void aPassengerLandsAtItsOffsetFromTheMovedEntity() {
        RegionGrid grid = new RegionGrid(RegionGrid.DEFAULT_SHIFT);
        int cellBlocks = 16 << grid.shift;
        int half = cellBlocks / 2;
        LongPredicate core = cell -> cell == grid.keyFor(0, 0);
        Vec3 destination = new Vec3(half - 3.5, 64, half - 3.5);
        Vec3 vehicle = new Vec3(10.5, 64, 10.5);
        assertTrue(EntityCommandProof.landsInCore(destination, vehicle, vehicle.add(0, 1.5, 0), grid, core),
                "a seated passenger lands on the destination");
        assertTrue(EntityCommandProof.landsInCore(destination, vehicle, new Vec3(10.5 + half - 4, 64, 10.5), grid, core),
                "offset passenger plus reach and margin stays inside the cell");
        assertFalse(EntityCommandProof.landsInCore(destination, vehicle, new Vec3(10.5 + half + 6, 64, 10.5), grid, core),
                "larger offset lands in the next cell");
        assertFalse(EntityCommandProof.landsInCore(destination, vehicle, new Vec3(10.5, 64, 10.5 - half), grid, core),
                "the offset counts in z as well");
    }

    @Test
    void mayMatchIsAPrefixFilterOnly() {
        assertTrue(EntityCommandProof.mayMatch("kill @e[type=marker,distance=..1]"));
        assertTrue(EntityCommandProof.mayMatch("/kill @n[type=item]"));
        assertTrue(EntityCommandProof.mayMatch("tp @e[type=marker,distance=..1] 0 0 0"));
        assertTrue(EntityCommandProof.mayMatch("execute if block 0 0 0 stone run kill @e[type=item]"));
        assertFalse(EntityCommandProof.mayMatch("kill @e"), "no options, no box");
        assertFalse(EntityCommandProof.mayMatch("tp @e 1024 64 64"), "no options, no box");
        assertFalse(EntityCommandProof.mayMatch("tp 0 0 0"));
        assertFalse(EntityCommandProof.mayMatch("kill Steve"));
        assertFalse(EntityCommandProof.mayMatch("tellraw @a \"x\""));
    }

    @Test
    void absoluteBoxIsVanillasOwnBox() {
        EntityCommandProof.Shape distance = proof("kill @e[type=minecraft:marker,distance=..3]");
        AABB a = EntityCommandProof.absoluteBox(distance.targets(), source(100.5, 64, 200.5));
        assertEquals(new AABB(97.5, 61, 197.5, 104.5, 68, 204.5), a, "distance=..r: [p-r, p+r+1]");
        EntityCommandProof.Shape absolute = proof("kill @e[type=minecraft:marker,x=10,y=64,z=10,distance=..3]");
        AABB b = EntityCommandProof.absoluteBox(absolute.targets(), source(100.5, 64, 200.5));
        assertEquals(new AABB(7, 61, 7, 14, 68, 14), b, "x/y/z replace the source position");
        EntityCommandProof.Shape delta = proof("kill @e[type=minecraft:item,x=0,y=0,z=0,dx=4,dy=2,dz=4]");
        AABB c = EntityCommandProof.absoluteBox(delta.targets(), source(100.5, 64, 200.5));
        assertEquals(new AABB(0, 0, 0, 5, 3, 5), c, "dx/dy/dz: each axis + 1");
    }

    @Test
    void columnsIncludeTheSectionSearchMargin() {
        RegionGrid grid = new RegionGrid(RegionGrid.DEFAULT_SHIFT);
        int cellBlocks = 16 << grid.shift;
        LongPredicate core = cell -> cell == grid.keyFor(0, 0);
        assertTrue(EntityCommandProof.columnsInCore(new AABB(10, 60, 10, 20, 70, 20), grid, core));
        assertTrue(EntityCommandProof.columnsInCore(new AABB(2, 60, 2, cellBlocks - 2.1, 70, cellBlocks - 2.1), grid, core),
                "the 2-block margin stays inside the cell");
        assertFalse(EntityCommandProof.columnsInCore(new AABB(1.9, 60, 10, 20, 70, 20), grid, core),
                "minX - 2 reaches the chunk column at x = -1");
        assertFalse(EntityCommandProof.columnsInCore(new AABB(10, 60, 10, cellBlocks - 2, 70, 20), grid, core),
                "maxX + 2 reaches the next cell");
        assertFalse(EntityCommandProof.columnsInCore(new AABB(10, 60, 10, 20000, 70, 20), grid, cell -> true),
                "a box wider than a few cells is never walked");
    }

    private static CommandSourceStack source(double x, double y, double z) {
        return new CommandSourceStack(CommandSource.NULL, new Vec3(x, y, z), Vec2.ZERO, null,
                LevelBasedPermissionSet.GAMEMASTER, CommonComponents.EMPTY, null);
    }
}
