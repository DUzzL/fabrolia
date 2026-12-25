package com.axalotl.fabrolia.common.mixin.carpet;

import com.axalotl.fabrolia.common.parallelised.utils.CarpetPiercingAttackCompat;
import net.minecraft.server.level.ServerPlayer;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Adapter for Carpet's anonymous {@code ActionType.ATTACK}. Intercepts its {@code isContinuous}
 * read so piercing weapons use the canonical STAB gate (and bypass Carpet's unconditional
 * attack-ticker reset on rejected stabs), leaving non-piercing and non-entity paths unchanged.
 */
@Pseudo
@Mixin(targets = "carpet.helpers.EntityPlayerActionPack$ActionType$2", remap = false)
public abstract class CarpetPiercingAttackMixin {

    @Inject(
            method = "execute(Lnet/minecraft/server/level/ServerPlayer;"
                    + "Lcarpet/helpers/EntityPlayerActionPack$Action;)Z",
            at = @At(value = "FIELD",
                    target = "Lcarpet/helpers/EntityPlayerActionPack$Action;isContinuous:Z",
                    opcode = Opcodes.GETFIELD,
                    ordinal = 0,
                    remap = false),
            cancellable = true,
            require = 1,
            allow = 1)
    private void fabrolia$useCanonicalPiercingAttack(
            ServerPlayer player, @Coerce Object action,
            CallbackInfoReturnable<Boolean> cir) {
        if (CarpetPiercingAttackCompat.tryHandleAttack(player)) {
            cir.setReturnValue(true);
        }
    }
}
