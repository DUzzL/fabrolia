package com.axalotl.fabrolia.common.mixin.commands;

import com.axalotl.fabrolia.common.utils.SelectorAbsence;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Set;

/** The tag proof of {@link SelectorAbsence} holds only while every entity's tags are tracked. */
@Mixin(Entity.class)
public abstract class SelectorTagSourceMixin {

    @Shadow
    @Final
    private Set<String> tags;

    @Inject(method = "<init>", at = @At("TAIL"))
    private void fabrolia$observeTagSet(CallbackInfo ci) {
        SelectorAbsence.observeEntity(((Entity) (Object) this).getClass(), this.tags);
    }
}
