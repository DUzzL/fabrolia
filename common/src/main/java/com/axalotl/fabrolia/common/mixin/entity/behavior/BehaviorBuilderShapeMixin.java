package com.axalotl.fabrolia.common.mixin.entity.behavior;

import com.axalotl.fabrolia.common.utils.DeclarativeShape;
import com.axalotl.fabrolia.common.utils.MemoryGate;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.mojang.datafixers.kinds.App;
import net.minecraft.world.entity.ai.behavior.OneShot;
import net.minecraft.world.entity.ai.behavior.declarative.BehaviorBuilder;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

import java.util.function.Function;

/** Hands the finished builder's memory conditions to the one-shot made from it. */
@Mixin(BehaviorBuilder.class)
public class BehaviorBuilderShapeMixin implements DeclarativeShape.Shaped {

    @Unique
    private DeclarativeShape fabrolia$shape;

    @Override
    public DeclarativeShape fabrolia$shape() {
        return fabrolia$shape;
    }

    @Override
    public void fabrolia$shape(DeclarativeShape shape) {
        fabrolia$shape = shape;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    @WrapMethod(method = "create(Ljava/util/function/Function;)Lnet/minecraft/world/entity/ai/behavior/OneShot;")
    private static OneShot fabrolia$gateOneShot(Function builder, Operation<OneShot> original) {
        Object[] built = new Object[1];
        Function<Object, App> watched = instance -> {
            App box = (App) builder.apply(instance);
            built[0] = box;
            return box;
        };
        OneShot oneShot = original.call(watched);
        MemoryGate gate = DeclarativeShape.of(built[0]).gate();
        if (gate != null && oneShot instanceof MemoryGate.Gated gated) gated.fabrolia$memoryGate(gate);
        return oneShot;
    }
}
