package com.axalotl.fabrolia.common.mixin.modwork;

import com.axalotl.fabrolia.common.regions.ForeignMainWork;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Code of other mods on Main closes a menu or sets experience, see {@link ForeignMainWork}. */
@Mixin(ServerPlayer.class)
public abstract class ServerPlayerMixin {

    @Inject(method = "doCloseContainer()V", at = @At("HEAD"))
    private void fabrolia$modClosesMenu(CallbackInfo ci) {
        if (ForeignMainWork.open()) ForeignMainWork.changes((ServerPlayer) (Object) this);
    }

    @ModifyVariable(method = {"setExperiencePoints(I)V", "setExperienceLevels(I)V"},
            at = @At("HEAD"), argsOnly = true, require = 2)
    private int fabrolia$modSetsExperience(int amount) {
        if (ForeignMainWork.open()) ForeignMainWork.changes((ServerPlayer) (Object) this);
        return amount;
    }
}
