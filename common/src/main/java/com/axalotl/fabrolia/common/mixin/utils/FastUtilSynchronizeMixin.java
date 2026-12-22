package com.axalotl.fabrolia.common.mixin.utils;

import it.unimi.dsi.fastutil.ints.Int2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import it.unimi.dsi.fastutil.objects.*;
import org.spongepowered.asm.mixin.Mixin;

/**
 * Puts a monitor on every method of these collections ({@link SynchronisePlugin}); on Fabric
 * only, NeoForge does not transform fastutil.
 *
 * <p>In a mixin config of its own ({@code fabrolia.fastutil.mixins.json}) that is not
 * {@code required}: a mod whose mixin plugin uses one of these classes loads it before any
 * mixin can change it (LibJF, needed by Respackopts, does so with
 * {@code Object2LongOpenHashMap}), and Mixin refuses to start a server whose required config
 * names such a class. The class then stays as fastutil ships it, as on NeoForge.
 */
@Mixin(value = {
        Int2ObjectLinkedOpenHashMap.class,
        LongLinkedOpenHashSet.class,
        ObjectOpenCustomHashSet.class,
        Long2LongOpenHashMap.class,
        Long2ObjectLinkedOpenHashMap.class,
        ReferenceOpenHashSet.class,
        Reference2ReferenceArrayMap.class,
        Object2LongOpenHashMap.class,
        IntArrayList.class,
        Reference2IntOpenHashMap.class,
        ReferenceArrayList.class,
        Object2ReferenceOpenCustomHashMap.class,
        Reference2LongOpenHashMap.class,
}, priority = 50000)
public class FastUtilSynchronizeMixin {
}
