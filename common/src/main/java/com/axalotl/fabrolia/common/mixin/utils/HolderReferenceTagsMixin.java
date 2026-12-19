package com.axalotl.fabrolia.common.mixin.utils;

import it.unimi.dsi.fastutil.objects.ReferenceArraySet;
import it.unimi.dsi.fastutil.objects.ReferenceLinkedOpenHashSet;
import it.unimi.dsi.fastutil.objects.ReferenceSet;
import it.unimi.dsi.fastutil.objects.ReferenceSets;
import net.minecraft.core.Holder;
import net.minecraft.tags.TagKey;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Collection;

/**
 * Every {@code is(tag)} on a block, item or entity type reads its holder's tag set. Vanilla
 * stores that set in a {@code ReferenceOpenHashSet}, one of the classes
 * {@link FastUtilSynchronizeMixin} synchronizes, so each tag check took the monitor of a set
 * that all island workers share. Each tag bind replaces the set with an ordered
 * snapshot outside that list. Empty and small sets check identity without hashing;
 * larger sets keep the ordered hash lookup. Only completed, read-only snapshots
 * are retained across lookups.
 */
@Mixin(Holder.Reference.class)
public abstract class HolderReferenceTagsMixin<T> {
    @Unique
    private static final ReferenceSet<?> FABROLIA_EMPTY_TAGS =
            ReferenceSets.unmodifiable(ReferenceSets.emptySet());

    @Shadow
    private ReferenceSet<TagKey<T>> tags;

    @Inject(method = "bindTags", at = @At("TAIL"), require = 1, allow = 1)
    private void fabrolia$unsynchronizedTags(Collection<TagKey<T>> newTags, CallbackInfo ci) {
        ReferenceSet<TagKey<T>> bound = this.tags;
        int size = bound.size();
        if (size == 0) {
            @SuppressWarnings("unchecked") // The shared set cannot contain a tag of any registry type.
            ReferenceSet<TagKey<T>> empty = (ReferenceSet<TagKey<T>>) FABROLIA_EMPTY_TAGS;
            this.tags = empty;
        } else if (size == 1) {
            this.tags = ReferenceSets.singleton(bound.iterator().next());
        } else {
            ReferenceSet<TagKey<T>> snapshot = size <= 4
                    ? new ReferenceArraySet<>(size) : new ReferenceLinkedOpenHashSet<>(size);
            // Holder.tags() uses the spliterator. Fastutil's hash iterator walks the opposite way.
            bound.spliterator().forEachRemaining(snapshot::add);
            this.tags = ReferenceSets.unmodifiable(snapshot);
        }
    }
}
