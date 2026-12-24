package com.axalotl.fabrolia.common.mixin.world;

import com.axalotl.fabrolia.common.utils.CrafterRecipes;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.minecraft.world.item.crafting.RecipeCache;
import net.minecraft.world.level.block.CrafterBlock;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Crafters and their screens look up recipes in the cache of their own thread, see {@link CrafterRecipes}. */
@Mixin(CrafterBlock.class)
public abstract class CrafterBlockMixin {

    @ModifyExpressionValue(method = "getPotentialResults", at = @At(value = "FIELD", opcode = Opcodes.GETSTATIC,
            target = "Lnet/minecraft/world/level/block/CrafterBlock;"
                    + "RECIPE_CACHE:Lnet/minecraft/world/item/crafting/RecipeCache;"))
    private static RecipeCache fabrolia$ofThisThread(RecipeCache shared) {
        return CrafterRecipes.ofThisThread();
    }
}
