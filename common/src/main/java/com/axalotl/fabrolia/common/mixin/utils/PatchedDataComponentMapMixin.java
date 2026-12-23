package com.axalotl.fabrolia.common.mixin.utils;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import it.unimi.dsi.fastutil.objects.Reference2ObjectArrayMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectMap;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.component.PatchedDataComponentMap;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import java.lang.invoke.VarHandle;
import java.util.Map;

/**
 * Items of one island are read by others while their owner changes them: the target search of every hostile mob
 * asks the equipment of all players of the level ({@code LivingEntity.getVisibilityPercent}). Vanilla changes the
 * patch map in place, and a reader could meet a grown size with the old arrays. A map that others can see never
 * changes here: every change builds a new one and publishes it when it is complete.
 */
@Mixin(PatchedDataComponentMap.class)
public abstract class PatchedDataComponentMapMixin {

    @Shadow private Reference2ObjectMap<DataComponentType<?>, Object> patch;

    @WrapOperation(method = {
            "set(Lnet/minecraft/core/component/DataComponentType;Ljava/lang/Object;)Ljava/lang/Object;",
            "remove",
            "applyPatch(Lnet/minecraft/core/component/DataComponentType;Ljava/lang/Object;)V"},
            at = @At(value = "INVOKE", target = "Lit/unimi/dsi/fastutil/objects/Reference2ObjectMap;"
                    + "put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"))
    private Object fabrolia$putInNewMap(Reference2ObjectMap<DataComponentType<?>, Object> map, Object type,
                                        Object value, Operation<Object> original) {
        Reference2ObjectMap<DataComponentType<?>, Object> next = new Reference2ObjectArrayMap<>(map);
        Object before = original.call(next, type, value);
        fabrolia$publish(next);
        return before;
    }

    @WrapOperation(method = {
            "set(Lnet/minecraft/core/component/DataComponentType;Ljava/lang/Object;)Ljava/lang/Object;",
            "remove",
            "applyPatch(Lnet/minecraft/core/component/DataComponentType;Ljava/lang/Object;)V"},
            at = @At(value = "INVOKE", target = "Lit/unimi/dsi/fastutil/objects/Reference2ObjectMap;"
                    + "remove(Ljava/lang/Object;)Ljava/lang/Object;"))
    private Object fabrolia$removeInNewMap(Reference2ObjectMap<DataComponentType<?>, Object> map, Object type,
                                           Operation<Object> original) {
        if (!map.containsKey(type)) return original.call(map, type);
        Reference2ObjectMap<DataComponentType<?>, Object> next = new Reference2ObjectArrayMap<>(map);
        Object before = original.call(next, type);
        fabrolia$publish(next);
        return before;
    }

    @WrapOperation(method = {"restorePatch", "clearPatch"}, at = @At(value = "INVOKE",
            target = "Lit/unimi/dsi/fastutil/objects/Reference2ObjectMap;clear()V"))
    private void fabrolia$clearInNewMap(Reference2ObjectMap<DataComponentType<?>, Object> map,
                                        Operation<Void> original) {
        fabrolia$publish(new Reference2ObjectArrayMap<>());
    }

    @WrapOperation(method = "restorePatch", at = @At(value = "INVOKE",
            target = "Lit/unimi/dsi/fastutil/objects/Reference2ObjectMap;putAll(Ljava/util/Map;)V"))
    private void fabrolia$putAllInNewMap(Reference2ObjectMap<DataComponentType<?>, Object> map, Map<?, ?> added,
                                         Operation<Void> original) {
        Reference2ObjectMap<DataComponentType<?>, Object> next = new Reference2ObjectArrayMap<>(map);
        original.call(next, added);
        fabrolia$publish(next);
    }

    /** The copy of a shared patch is visible as soon as it is stored. */
    @WrapOperation(method = "ensureMapOwnership", at = @At(value = "FIELD", opcode = Opcodes.PUTFIELD,
            target = "Lnet/minecraft/core/component/PatchedDataComponentMap;"
                    + "patch:Lit/unimi/dsi/fastutil/objects/Reference2ObjectMap;"))
    private void fabrolia$publishOwnCopy(PatchedDataComponentMap self,
                                         Reference2ObjectMap<DataComponentType<?>, Object> copy,
                                         Operation<Void> original) {
        VarHandle.storeStoreFence();
        original.call(self, copy);
    }

    @Unique
    private void fabrolia$publish(Reference2ObjectMap<DataComponentType<?>, Object> complete) {
        // The map's fields are not final: without the fence a reader could see it before its content.
        VarHandle.storeStoreFence();
        this.patch = complete;
    }
}
