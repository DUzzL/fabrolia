package com.axalotl.fabrolia.common.mixin.utils;

import com.axalotl.fabrolia.api.utils.ConcurrentCollections;
import com.axalotl.fabrolia.api.utils.ConcurrentList;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.util.ClassInstanceMultiMap;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.AbstractCollection;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collector;

@Mixin(value = ClassInstanceMultiMap.class, priority = 1100)
public abstract class ClassInstanceMultiMapMixin<T> extends AbstractCollection<T> {

    @Final
    @Mutable
    @Shadow
    private Map<Class<?>, List<T>> byClass;

    @Final
    @Mutable
    @Shadow
    private List<T> allInstances;

    @Inject(method = "<init>(Ljava/lang/Class;)V", at = @At("RETURN"))
    private void fabrolia$forceConcurrent(Class<T> baseClass, CallbackInfo ci) {
        this.allInstances = new ConcurrentList<>();
        this.byClass = new ConcurrentHashMap<>();
        this.byClass.put(baseClass, this.allInstances);
    }

    @WrapMethod(method = "iterator")
    private Iterator<T> fabrolia$directIterator(Operation<Iterator<T>> original) {
        return ((ConcurrentList<T>) this.allInstances).readOnlyIterator();
    }

    @SuppressWarnings("unchecked")
    @WrapMethod(method = "find")
    private <S> Collection<S> fabrolia$findFast(Class<S> index, Operation<Collection<S>> original) {
        List<T> hit = this.byClass.get(index);
        if (hit != null) {
            return (Collection<S>) ((ConcurrentList<T>) hit).readOnlyView();
        }
        synchronized (this) {
            // Keep the canonical snapshot and typed-index publication atomic
            // with complete mutations, including Lithium RETURN callbacks.
            return original.call(index);
        }
    }

    @WrapOperation(method = "find", at = @At(value = "INVOKE",
            target = "Ljava/util/Collections;unmodifiableCollection(Ljava/util/Collection;)Ljava/util/Collection;"))
    private <S> Collection<S> fabrolia$cachedFindView(Collection<S> matches, Operation<Collection<S>> original) {
        // Cache on the bucket itself: vanilla still validates and defines the class keys.
        return ((ConcurrentList<S>) matches).readOnlyView();
    }

    @WrapMethod(method = "add")
    private boolean fabrolia$serializeAdd(T entity, Operation<Boolean> original) {
        synchronized (this) {
            return original.call(entity);
        }
    }

    @WrapMethod(method = "remove")
    private boolean fabrolia$serializeRemove(Object entity, Operation<Boolean> original) {
        synchronized (this) {
            return original.call(entity);
        }
    }

    @ModifyArg(method = "lambda$find$0", at = @At(value = "INVOKE", target = "Ljava/util/stream/Stream;collect(Ljava/util/stream/Collector;)Ljava/lang/Object;"))
    private Collector<T, ?, List<T>> overwriteCollectToList(Collector<T, ?, List<T>> collector) {
        return ConcurrentCollections.toList();
    }

    @WrapOperation(method = "remove", at = @At(value = "INVOKE", target = "Ljava/util/List;remove(Ljava/lang/Object;)Z"))
    private boolean fabrolia$nullSafeListRemove(List<T> list, Object obj, Operation<Boolean> original) {
        return list != null && original.call(list, obj);
    }

    @WrapOperation(method = "add", at = @At(value = "INVOKE", target = "Ljava/util/List;add(Ljava/lang/Object;)Z"))
    private boolean fabrolia$nullSafeListAdd(List<T> list, Object obj, Operation<Boolean> original) {
        return list != null && original.call(list, obj);
    }
}
