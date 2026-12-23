package com.axalotl.fabrolia.fabric.mixin.attachment;

import com.axalotl.fabrolia.common.compat.SharedAttachments;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.fabricmc.fabric.api.attachment.v1.AttachmentTarget;
import net.fabricmc.fabric.api.attachment.v1.AttachmentType;
import net.fabricmc.fabric.impl.attachment.GlobalAttachmentsImpl;
import net.minecraft.world.level.Level;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Dynamic;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import java.util.IdentityHashMap;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * See {@link SharedAttachments}: Fabric API's attachments of a level and of the server. Those of an entity, a
 * block entity or a chunk have one owner and stay as they are.
 *
 * <p>The maps exist from the start, so two islands that attach the first value find the same one. The priority
 * is above Fabric API's own (1000): the methods come from its {@code AttachmentTargetsMixin}, whose content can
 * change with any version, hence optional.
 */
@Mixin(value = {Level.class, GlobalAttachmentsImpl.class}, priority = 1500)
public abstract class SharedAttachmentTargetsMixin implements AttachmentTarget {
    @Unique
    private final SharedAttachments<Object, Object> fabrolia$values = new SharedAttachments<>();
    @Unique
    private final SharedAttachments<Object, Object> fabrolia$synced = new SharedAttachments<>();
    @Unique
    private final SharedAttachments<Object, Object> fabrolia$listeners = new SharedAttachments<>();

    @Dynamic("merged by net.fabricmc.fabric.mixin.attachment.AttachmentTargetsMixin")
    @ModifyExpressionValue(method = "setAttached", remap = false, require = 0,
            at = @At(value = "NEW", target = "java/util/IdentityHashMap"))
    private IdentityHashMap<?, ?> fabrolia$sharedValues(IdentityHashMap<?, ?> plain) {
        return this.fabrolia$values;
    }

    @Dynamic("merged by net.fabricmc.fabric.mixin.attachment.AttachmentTargetsMixin")
    @ModifyExpressionValue(method = "fabric_readAttachmentsFromNbt", remap = false, require = 0,
            at = @At(value = "INVOKE", target = "Lnet/fabricmc/fabric/impl/attachment/AttachmentSerializingImpl;"
                    + "deserializeAttachmentData(Lnet/minecraft/world/level/storage/ValueInput;)Ljava/util/IdentityHashMap;"))
    @SuppressWarnings("unchecked")
    private @Nullable IdentityHashMap<?, ?> fabrolia$sharedLoadedValues(@Nullable IdentityHashMap<?, ?> loaded) {
        if (loaded == null) return null;
        this.fabrolia$values.load((IdentityHashMap<Object, Object>) loaded);
        return this.fabrolia$values;
    }

    /** The second of three: the others make the set of delayed changes, which only block entities and chunks have. */
    @Dynamic("merged by net.fabricmc.fabric.mixin.attachment.AttachmentTargetsMixin")
    @ModifyExpressionValue(method = "acknowledgeSyncedEntry", remap = false, require = 0,
            at = @At(value = "NEW", target = "java/util/IdentityHashMap", ordinal = 1))
    private IdentityHashMap<?, ?> fabrolia$sharedSynced(IdentityHashMap<?, ?> plain) {
        return this.fabrolia$synced;
    }

    @Dynamic("merged by net.fabricmc.fabric.mixin.attachment.AttachmentTargetsMixin")
    @ModifyExpressionValue(method = "onAttachedSet", remap = false, require = 0,
            at = @At(value = "NEW", target = "java/util/IdentityHashMap"))
    private IdentityHashMap<?, ?> fabrolia$sharedListeners(IdentityHashMap<?, ?> plain) {
        return this.fabrolia$listeners;
    }

    @Override
    public <A> A getAttachedOrSet(AttachmentType<A> type, A defaultValue) {
        Objects.requireNonNull(defaultValue, "default value cannot be null");
        A attached = this.getAttached(type);
        return attached != null ? attached : fabrolia$attachFirst(type, defaultValue);
    }

    @Override
    public <A> A getAttachedOrCreate(AttachmentType<A> type, Supplier<A> initializer) {
        A attached = this.getAttached(type);
        return attached != null ? attached : fabrolia$attachFirst(type,
                Objects.requireNonNull(initializer.get(), "initializer result cannot be null"));
    }

    /** Two islands can ask for the first value at once: both get the same one, and only that is attached. */
    @Unique
    @SuppressWarnings("unchecked")
    private <A> A fabrolia$attachFirst(AttachmentType<A> type, A value) {
        A others = (A) this.fabrolia$values.claimFirst(type, value);
        if (others != null) return others;
        try {
            this.setAttached(type, value);
        } finally {
            this.fabrolia$values.firstStored(type);
        }
        return value;
    }
}
