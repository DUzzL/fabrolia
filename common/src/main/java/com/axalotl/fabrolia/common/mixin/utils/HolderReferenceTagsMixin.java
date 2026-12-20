package com.axalotl.fabrolia.common.mixin.utils;

import it.unimi.dsi.fastutil.objects.ReferenceLinkedOpenHashSet;
import it.unimi.dsi.fastutil.objects.ReferenceSet;
import it.unimi.dsi.fastutil.objects.ReferenceSets;
import net.minecraft.core.Holder;
import net.minecraft.tags.TagKey;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Collection;

/**
 * Every {@code is(tag)} on a block, item or entity type reads its holder's tag set. Vanilla
 * stores that set in a {@code ReferenceOpenHashSet}, one of the classes
 * {@link FastUtilSynchronizeMixin} synchronizes, so each tag check took the monitor of a set
 * that all island workers share. The set is replaced on every tag reload and never changed
 * in place. This stores the same elements, in the same iteration order and with the same
 * identity semantics, in a set class outside that list. The unmodifiable wrapper publishes
 * the set through a final field.
 */
@Mixin(Holder.Reference.class)
public abstract class HolderReferenceTagsMixin<T> {
    @Shadow
    private ReferenceSet<TagKey<T>> tags;

    @Inject(method = "bindTags", at = @At("TAIL"), require = 1, allow = 1)
    private void fabrolia$unsynchronizedTags(Collection<TagKey<T>> newTags, CallbackInfo ci) {
        this.tags = ReferenceSets.unmodifiable(new ReferenceLinkedOpenHashSet<>(this.tags));
    }
}
