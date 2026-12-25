package com.axalotl.fabrolia.common.mixin.world;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;
import net.minecraft.world.level.storage.SavedDataStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Makes {@code cache} concurrent so hit paths in {@code get} and {@code computeIfAbsent} stay lock-free,
 * while misses (disk reads), {@code set}, and creating {@code computeIfAbsent} serialize on this monitor
 * so each type is loaded or created once and a miss cannot overwrite a newer {@code set}.
 */
@Mixin(SavedDataStorage.class)
public abstract class SavedDataStorageMixin {
    @Shadow
    private final Map<SavedDataType<?>, Optional<SavedData>> cache = new ConcurrentHashMap<>();

    @WrapMethod(method = "get")
    private <T extends SavedData> T fabrolia$lockFreeHit(SavedDataType<T> type, Operation<T> original) {
        if (this.cache.containsKey(type)) return original.call(type);
        synchronized (this) {
            return original.call(type);
        }
    }

    @WrapMethod(method = "computeIfAbsent")
    @SuppressWarnings("unchecked")
    private <T extends SavedData> T fabrolia$serializedCreate(
            SavedDataType<T> type, Operation<T> original) {
        Optional<SavedData> cached = this.cache.get(type);
        if (cached != null && cached.isPresent()) return (T) cached.get();
        synchronized (this) {
            return original.call(type);
        }
    }

    @WrapMethod(method = "set")
    private synchronized <T extends SavedData> void fabrolia$serializedSet(
            SavedDataType<T> type, T data, Operation<Void> original) {
        original.call(type, data);
    }
}
