package com.axalotl.fabrolia.common.utils;

import com.axalotl.fabrolia.common.testsupport.TestAsm;
import com.axalotl.fabrolia.common.testsupport.TestSources;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.crafting.RecipeCache;
import net.minecraft.world.level.block.CrafterBlock;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CrafterRecipesTest {

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void eachThreadKeepsItsOwnCacheOfVanillasSize() throws Exception {
        RecipeCache mine = CrafterRecipes.ofThisThread();
        List<RecipeCache> other = new ArrayList<>();
        Thread worker = new Thread(() -> other.add(CrafterRecipes.ofThisThread()));
        worker.start();
        worker.join();
        assertSame(mine, CrafterRecipes.ofThisThread());
        assertNotSame(mine, other.getFirst());
        Field shared = CrafterBlock.class.getDeclaredField("RECIPE_CACHE");
        shared.setAccessible(true);
        assertEquals(entries((RecipeCache) shared.get(null)), entries(mine));
    }

    /** The only use of vanilla's cache is the one that the mixin replaces. */
    @Test
    void theMixinCoversEveryUseOfTheSharedCache() throws Exception {
        List<String> uses = new ArrayList<>();
        for (MethodNode method : TestAsm.readClass(TestAsm.readClassBytes(CrafterBlock.class)).methods) {
            for (var insn : method.instructions) {
                if (insn.getOpcode() == Opcodes.GETSTATIC && insn instanceof FieldInsnNode field
                        && field.name.equals("RECIPE_CACHE")) uses.add(method.name);
            }
        }
        assertEquals(List.of("getPotentialResults"), uses);
        String mixin = TestSources.fabroliaSourceOrThrow("common/mixin/world/CrafterBlockMixin.java");
        assertTrue(mixin.contains("method = \"getPotentialResults\"") && mixin.contains("\"RECIPE_CACHE:"), mixin);
    }

    private static int entries(RecipeCache cache) throws ReflectiveOperationException {
        Field entries = RecipeCache.class.getDeclaredField("entries");
        entries.setAccessible(true);
        return Array.getLength(entries.get(cache));
    }
}
