package com.axalotl.fabrolia.common.mixin.commands;

import com.axalotl.fabrolia.common.utils.SelectorAbsence;
import com.axalotl.fabrolia.common.utils.SelectorIndex;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Set;
import java.util.UUID;

/** {@link SelectorAbsence} and {@link SelectorIndex} hold only while they see tags and UUIDs. */
@Mixin(Entity.class)
public abstract class SelectorTagSourceMixin {

    @Shadow
    @Final
    private Set<String> tags;

    @Shadow
    protected UUID uuid;

    @Inject(method = "setUUID", at = @At("HEAD"))
    private void fabrolia$observeRename(UUID renamed, CallbackInfo ci) {
        // A member stays filed under its old UUID. /data merge sets the same one again.
        if (!renamed.equals(this.uuid)) SelectorIndex.renamed(this.tags);
    }

    @Inject(method = "<init>", at = @At("TAIL"))
    private void fabrolia$observeTagSet(CallbackInfo ci) {
        SelectorAbsence.observeEntity(((Entity) (Object) this).getClass(), this.tags);
    }
}
