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

/** Tier A1 of the narrower command fence: the static proof of {@link EntityCommandProof}. */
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
                // other roots and chains (A2 and later)
                "execute if block 0 64 0 minecraft:stone run kill @e[type=minecraft:marker,distance=..3]",
                "tp @e[type=minecraft:marker,distance=..3] 0 70 0",
                "say @e[type=minecraft:marker,distance=..3]",
                // vanilla parse errors fail the same way on both paths; they stay routed
                "kill @e[type=minecraft:marker,distance=..3] extra",
                "kill @e[type=minecraft:nonexistent,distance=..3]")) {
            assertNull(proof(command), () -> "should route: " + command);
        }
    }

    @Test
    void mayMatchIsAPrefixFilterOnly() {
        assertTrue(EntityCommandProof.mayMatch("kill @e[type=marker,distance=..1]"));
        assertTrue(EntityCommandProof.mayMatch("/kill @e"));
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
        // Core = the single cell of chunks 0..7 x 0..7 (blocks 0..127).
        LongPredicate core = cell -> cell == grid.keyFor(0, 0);
        assertTrue(EntityCommandProof.columnsInCore(new AABB(10, 60, 10, 20, 70, 20), grid, core));
        assertTrue(EntityCommandProof.columnsInCore(new AABB(2, 60, 2, 125.9, 70, 125.9), grid, core),
                "the 2-block margin stays inside the cell");
        assertFalse(EntityCommandProof.columnsInCore(new AABB(1.9, 60, 10, 20, 70, 20), grid, core),
                "minX - 2 reaches the chunk column at x = -1");
        assertFalse(EntityCommandProof.columnsInCore(new AABB(10, 60, 10, 126, 70, 20), grid, core),
                "maxX + 2 reaches x = 128, the next cell");
        assertFalse(EntityCommandProof.columnsInCore(new AABB(10, 60, 10, 20000, 70, 20), grid, cell -> true),
                "a box wider than a few cells is never walked");
    }

    private static CommandSourceStack source(double x, double y, double z) {
        return new CommandSourceStack(CommandSource.NULL, new Vec3(x, y, z), Vec2.ZERO, null,
                LevelBasedPermissionSet.GAMEMASTER, CommonComponents.EMPTY, null);
    }
}
