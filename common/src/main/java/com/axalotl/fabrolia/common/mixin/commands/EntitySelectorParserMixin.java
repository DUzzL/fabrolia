package com.axalotl.fabrolia.common.mixin.commands;

import com.axalotl.fabrolia.common.utils.SelectorAbsence;
import net.minecraft.commands.arguments.selector.EntitySelectorParser;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

import java.util.List;
import java.util.function.Predicate;

@Mixin(EntitySelectorParser.class)
public abstract class EntitySelectorParserMixin implements SelectorAbsence.Parser {

    @Shadow
    @Final
    private List<Predicate<Entity>> predicates;

    @Override
    public List<Predicate<Entity>> fabrolia$predicates() {
        return this.predicates;
    }

    @ModifyArg(method = "parseSelector", require = 0,
            at = @At(value = "INVOKE", target = "Ljava/util/List;add(Ljava/lang/Object;)Z"))
    @SuppressWarnings("unchecked")
    private Object fabrolia$describeAliveCheck(Object predicate) {
        return SelectorAbsence.parserPredicate((Predicate<Entity>) predicate);
    }
}
