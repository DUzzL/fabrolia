package com.axalotl.fabrolia.common.mixin.entity.behavior;

import com.axalotl.fabrolia.common.utils.DeclarativeShape;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.mojang.datafixers.kinds.App;
import net.minecraft.world.entity.ai.behavior.declarative.BehaviorBuilder;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.MemoryStatus;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Records each builder node as it is made, from the same arguments vanilla composes it from.
 * {@code ap5} and larger are Applicative defaults built out of these methods.
 */
@SuppressWarnings("rawtypes")
@Mixin(BehaviorBuilder.Instance.class)
public class BehaviorBuilderInstanceShapeMixin {

    @ModifyReturnValue(method = "registered", at = @At("RETURN"))
    private BehaviorBuilder fabrolia$registered(BehaviorBuilder node, MemoryModuleType type) {
        return fabrolia$record(node, DeclarativeShape.condition(type, MemoryStatus.REGISTERED));
    }

    @ModifyReturnValue(method = "present", at = @At("RETURN"))
    private BehaviorBuilder fabrolia$present(BehaviorBuilder node, MemoryModuleType type) {
        return fabrolia$record(node, DeclarativeShape.condition(type, MemoryStatus.VALUE_PRESENT));
    }

    @ModifyReturnValue(method = "absent", at = @At("RETURN"))
    private BehaviorBuilder fabrolia$absent(BehaviorBuilder node, MemoryModuleType type) {
        return fabrolia$record(node, DeclarativeShape.condition(type, MemoryStatus.VALUE_ABSENT));
    }

    @ModifyReturnValue(method = "point(Ljava/lang/Object;)Lnet/minecraft/world/entity/ai/behavior/declarative/BehaviorBuilder;",
            at = @At("RETURN"))
    private BehaviorBuilder fabrolia$point(BehaviorBuilder node, Object value) {
        return fabrolia$record(node, DeclarativeShape.constant(value));
    }

    @ModifyReturnValue(method = "point(Ljava/util/function/Supplier;Ljava/lang/Object;)Lnet/minecraft/world/entity/ai/behavior/declarative/BehaviorBuilder;",
            at = @At("RETURN"))
    private BehaviorBuilder fabrolia$namedPoint(BehaviorBuilder node, Supplier name, Object value) {
        return fabrolia$record(node, DeclarativeShape.constant(value));
    }

    @ModifyReturnValue(method = "map(Ljava/util/function/Function;Lcom/mojang/datafixers/kinds/App;)Lnet/minecraft/world/entity/ai/behavior/declarative/BehaviorBuilder;",
            at = @At("RETURN"))
    private BehaviorBuilder fabrolia$map(BehaviorBuilder node, Function function, App child) {
        return fabrolia$record(node, DeclarativeShape.map(function, DeclarativeShape.of(child)));
    }

    /** {@code lift1(f).apply(a)} evaluates {@code a}, then {@code f}. */
    @SuppressWarnings("unchecked")
    @ModifyReturnValue(method = "lift1(Lcom/mojang/datafixers/kinds/App;)Ljava/util/function/Function;",
            at = @At("RETURN"))
    private Function fabrolia$lift(Function lifted, App function) {
        return argument -> {
            Object node = lifted.apply(argument);
            if (node instanceof DeclarativeShape.Shaped shaped) {
                shaped.fabrolia$shape(DeclarativeShape.apply(
                        DeclarativeShape.of(function), DeclarativeShape.of(argument)));
            }
            return node;
        };
    }

    @ModifyReturnValue(method = "ap2(Lcom/mojang/datafixers/kinds/App;Lcom/mojang/datafixers/kinds/App;Lcom/mojang/datafixers/kinds/App;)Lnet/minecraft/world/entity/ai/behavior/declarative/BehaviorBuilder;",
            at = @At("RETURN"))
    private BehaviorBuilder fabrolia$ap2(BehaviorBuilder node, App function, App a, App b) {
        return fabrolia$record(node, DeclarativeShape.apply(DeclarativeShape.of(function),
                DeclarativeShape.of(a), DeclarativeShape.of(b)));
    }

    @ModifyReturnValue(method = "ap3(Lcom/mojang/datafixers/kinds/App;Lcom/mojang/datafixers/kinds/App;Lcom/mojang/datafixers/kinds/App;Lcom/mojang/datafixers/kinds/App;)Lnet/minecraft/world/entity/ai/behavior/declarative/BehaviorBuilder;",
            at = @At("RETURN"))
    private BehaviorBuilder fabrolia$ap3(BehaviorBuilder node, App function, App a, App b, App c) {
        return fabrolia$record(node, DeclarativeShape.apply(DeclarativeShape.of(function),
                DeclarativeShape.of(a), DeclarativeShape.of(b), DeclarativeShape.of(c)));
    }

    @ModifyReturnValue(method = "ap4(Lcom/mojang/datafixers/kinds/App;Lcom/mojang/datafixers/kinds/App;Lcom/mojang/datafixers/kinds/App;Lcom/mojang/datafixers/kinds/App;Lcom/mojang/datafixers/kinds/App;)Lnet/minecraft/world/entity/ai/behavior/declarative/BehaviorBuilder;",
            at = @At("RETURN"))
    private BehaviorBuilder fabrolia$ap4(BehaviorBuilder node, App function, App a, App b, App c, App d) {
        return fabrolia$record(node, DeclarativeShape.apply(DeclarativeShape.of(function),
                DeclarativeShape.of(a), DeclarativeShape.of(b), DeclarativeShape.of(c), DeclarativeShape.of(d)));
    }

    @Unique
    private static BehaviorBuilder fabrolia$record(BehaviorBuilder node, DeclarativeShape shape) {
        if ((Object) node instanceof DeclarativeShape.Shaped shaped) shaped.fabrolia$shape(shape);
        return node;
    }
}
