package com.axalotl.fabrolia.common.mixin.orderid;

import com.axalotl.fabrolia.common.regions.CommandState;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.storage.CommandStorage;
import org.spongepowered.asm.mixin.Mixin;

import java.util.stream.Stream;

/**
 * Guards command storage under {@link CommandState}'s read side so namespace/path maps do not change
 * under readers. Inline command-state writers receive a copy from {@code get} because {@code data modify}
 * mutates the returned tag in place; fenced writers keep vanilla's in-place edit.
 */
@Mixin(CommandStorage.class)
public abstract class CommandStorageCommandStateMixin {

    @WrapMethod(method = "get")
    private CompoundTag fabrolia$getReadsCommandState(Identifier id, Operation<CompoundTag> original) {
        return CommandState.readValue(() -> {
            CompoundTag tag = original.call(id);
            return CommandState.inlineWriterOnThisThread() ? tag.copy() : tag;
        });
    }

    @WrapMethod(method = "set")
    private void fabrolia$setReadsCommandState(Identifier id, CompoundTag tag, Operation<Void> original) {
        CommandState.read(() -> {
            original.call(id, tag);
        });
    }

    @WrapMethod(method = "keys")
    private Stream<Identifier> fabrolia$keysReadCommandState(Operation<Stream<Identifier>> original) {
        // The stream is lazy: materialise it while the read side is held.
        return CommandState.readValue(() -> original.call().toList().stream());
    }
}
