package com.axalotl.fabrolia.common.mixin.commands;

import com.axalotl.fabrolia.common.parallelised.utils.SelectorTypeTag;
import com.axalotl.fabrolia.common.regions.IslandFunctionScope;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.selector.EntitySelector;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntityTypeTest;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;
import java.util.function.Predicate;

/**
 * Owner-local function bodies may evaluate only {@code @s}: a root line's
 * fan-out is evaluated by its partition, never through vanilla's global
 * enumeration (PlayerList / every level's entity lookup).
 */
@Mixin(EntitySelector.class)
public abstract class IslandFunctionSelectorGuardMixin {

    @Shadow
    public abstract boolean isSelfSelector();

    @Shadow @Final private List<Predicate<Entity>> contextFreePredicates;
    @Shadow @Final private static EntityTypeTest<Entity, ?> ANY_TYPE;

    // Only the unbounded lookup. Do not skip earlier user predicates (e.g. a random loot
    // condition): the first predicate of @e and @n is vanilla's alive check.
    @ModifyExpressionValue(method = "addEntities", at = @At(value = "FIELD", ordinal = 1,
            target = "Lnet/minecraft/commands/arguments/selector/EntitySelector;type:Lnet/minecraft/world/level/entity/EntityTypeTest;"))
    private EntityTypeTest<Entity, ?> fabrolia$typeTag(EntityTypeTest<Entity, ?> type) {
        if (type == ANY_TYPE && contextFreePredicates.size() > 1
                && contextFreePredicates.get(1) instanceof SelectorTypeTag tag) return tag;
        return type;
    }

    @Inject(method = "findEntities", at = @At("HEAD"))
    private void fabrolia$guardEntities(CommandSourceStack sender,
                                        CallbackInfoReturnable<List<?>> cir) {
        if (!this.isSelfSelector()) {
            IslandFunctionScope.forbid("a global entity selector enumeration");
        }
    }

    @Inject(method = "findPlayers", at = @At("HEAD"))
    private void fabrolia$guardPlayers(CommandSourceStack sender,
                                       CallbackInfoReturnable<List<?>> cir) {
        if (!this.isSelfSelector()) {
            IslandFunctionScope.forbid("a global player selector enumeration");
        }
    }
}
