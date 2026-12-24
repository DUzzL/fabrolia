package com.axalotl.fabrolia.common.utils;

import net.minecraft.world.item.crafting.RecipeCache;

/**
 * The last recipes that crafters looked up, once for each thread.
 *
 * <p>Vanilla has one such cache in a static field, and every look moves its entries. With crafters on several threads
 * entries get lost, and right after a reload of the data packs a crafter could still find a recipe that is gone. What
 * a look finds does not depend on what the cache holds, so a cache for each thread gives the same results.
 */
public final class CrafterRecipes {

    /** As many entries as in vanilla. */
    private static final int CAPACITY = 10;
    private static final ThreadLocal<RecipeCache> OWN = ThreadLocal.withInitial(() -> new RecipeCache(CAPACITY));

    private CrafterRecipes() {
    }

    public static RecipeCache ofThisThread() {
        return OWN.get();
    }
}
