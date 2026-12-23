package com.axalotl.fabrolia.neoforge.mixin.attachment;

import com.axalotl.fabrolia.common.compat.SharedAttachments;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.neoforged.neoforge.attachment.AttachmentSync;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.Map;

/** See {@link SharedAttachments}. */
@Mixin(AttachmentSync.class)
public abstract class AttachmentSyncMixin {
    /**
     * What a player gets on arrival: the types to send are listed first, then their values are read. An island
     * can remove one in between.
     */
    @ModifyExpressionValue(method = "syncInitialAttachments", at = @At(value = "FIELD",
            target = "Lnet/neoforged/neoforge/attachment/AttachmentHolder;attachments:Ljava/util/Map;"))
    private static @Nullable Map<?, ?> fabrolia$ofOneMoment(@Nullable Map<?, ?> attachments) {
        return attachments instanceof SharedAttachments<?, ?> shared ? shared.snapshot() : attachments;
    }
}
