package com.axalotl.fabrolia.neoforge.mixin.attachment;

import com.axalotl.fabrolia.common.compat.SharedAttachments;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.llamalad7.mixinextras.sugar.ref.LocalRef;
import net.minecraft.server.level.ServerLevel;
import net.neoforged.neoforge.attachment.AttachmentHolder;
import net.neoforged.neoforge.attachment.AttachmentType;
import net.neoforged.neoforge.attachment.SessionData;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Map;

/**
 * See {@link SharedAttachments}: NeoForge's attachments of a level and of the server. Those of an entity, a
 * block entity or a chunk have one owner and stay as they are.
 */
@Mixin(AttachmentHolder.class)
public abstract class AttachmentHolderMixin {
    @Shadow
    @Nullable Map<AttachmentType<?>, Object> attachments;

    /** From the start, so two islands that attach the first value find the same map. */
    @Inject(method = "<init>", at = @At("RETURN"))
    private void fabrolia$shareAttachments(CallbackInfo ci) {
        if ((Object) this instanceof ServerLevel || (Object) this instanceof SessionData) {
            this.attachments = new SharedAttachments<>();
        }
    }

    /** Two islands can ask for the first value at once: both get the same one. */
    @WrapOperation(method = "getData", at = @At(value = "INVOKE",
            target = "Ljava/util/Map;put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"))
    private Object fabrolia$keepFirstValue(Map<Object, Object> map, Object type, Object value,
                                           Operation<Object> original, @Local(index = 2) LocalRef<Object> result) {
        if (!(map instanceof SharedAttachments)) return original.call(map, type, value);
        Object others = map.putIfAbsent(type, value);
        if (others != null) result.set(others);
        return others;
    }
}
