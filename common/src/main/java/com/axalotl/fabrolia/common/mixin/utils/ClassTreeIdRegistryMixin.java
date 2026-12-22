package com.axalotl.fabrolia.common.mixin.utils;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import net.minecraft.util.ClassTreeIdRegistry;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/**
 * The registry of synched entity data. The constructor of every entity asks it how many fields its
 * class has, and the first entity of a class adds that class from the static initialiser: on one
 * island, while others construct entities. A definition works on vanilla's map under a lock and
 * publishes a copy that never changes again; every read takes the published copy.
 */
@Mixin(ClassTreeIdRegistry.class)
public abstract class ClassTreeIdRegistryMixin {

    @Shadow
    @Final
    private Object2IntMap<Class<?>> classToLastIdCache;

    @Unique
    private volatile Object2IntMap<Class<?>> fabrolia$published;

    @ModifyExpressionValue(method = "getLastIdFor", at = @At(value = "FIELD", opcode = Opcodes.GETFIELD,
            target = "Lnet/minecraft/util/ClassTreeIdRegistry;classToLastIdCache:Lit/unimi/dsi/fastutil/objects/Object2IntMap;"),
            require = 2)
    private Object2IntMap<Class<?>> fabrolia$readPublished(Object2IntMap<Class<?>> live) {
        Object2IntMap<Class<?>> published = fabrolia$published;
        return published != null ? published : live;
    }

    @WrapMethod(method = "define")
    private int fabrolia$publishDefinition(Class<?> clazz, Operation<Integer> original) {
        synchronized (this) {
            int id = original.call(clazz);
            Object2IntOpenHashMap<Class<?>> copy = new Object2IntOpenHashMap<>(classToLastIdCache);
            copy.defaultReturnValue(ClassTreeIdRegistry.NO_ID_VALUE);
            fabrolia$published = copy;
            return id;
        }
    }
}
