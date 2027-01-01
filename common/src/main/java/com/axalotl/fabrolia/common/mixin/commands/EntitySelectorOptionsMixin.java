package com.axalotl.fabrolia.common.mixin.commands;

import com.axalotl.fabrolia.common.parallelised.utils.SelectorTypeTag;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.commands.arguments.selector.EntitySelectorParser;
import net.minecraft.commands.arguments.selector.options.EntitySelectorOptions;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.function.Predicate;

@Mixin(EntitySelectorOptions.class)
public abstract class EntitySelectorOptionsMixin {
    @WrapOperation(method = "lambda$bootStrap$35", at = @At(value = "INVOKE", ordinal = 0,
            target = "Lnet/minecraft/commands/arguments/selector/EntitySelectorParser;addPredicate(Ljava/util/function/Predicate;)V"))
    private static void fabrolia$rememberTypeTag(EntitySelectorParser parser, Predicate<Entity> predicate,
                                                 Operation<Void> original, @Local boolean inverted,
                                                 @Local TagKey<EntityType<?>> tag) {
        original.call(parser, inverted ? predicate : new SelectorTypeTag(tag, predicate));
    }
}
