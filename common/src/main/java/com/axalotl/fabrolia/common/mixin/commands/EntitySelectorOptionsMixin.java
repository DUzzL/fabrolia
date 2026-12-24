package com.axalotl.fabrolia.common.mixin.commands;

import com.axalotl.fabrolia.common.utils.SelectorAbsence;
import net.minecraft.commands.arguments.selector.options.EntitySelectorOptions;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/** Records what the {@code tag}, {@code type} and {@code scores} predicates ask for. */
@Mixin(EntitySelectorOptions.class)
public abstract class EntitySelectorOptionsMixin {

    @ModifyVariable(method = "register", at = @At("HEAD"), argsOnly = true)
    private static EntitySelectorOptions.Modifier fabrolia$describeOption(
            EntitySelectorOptions.Modifier modifier, String name) {
        return SelectorAbsence.describing(name, modifier,
                parser -> ((SelectorAbsence.Parser) parser).fabrolia$predicates());
    }
}
