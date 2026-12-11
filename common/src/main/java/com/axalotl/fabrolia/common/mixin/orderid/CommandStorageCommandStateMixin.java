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
 * Design 12: command storage under {@link CommandState}. Every access takes the read side, so the
 * namespace and path maps never change under a reader. {@code get} returns the stored compound
 * itself and {@code data modify} edits it in place before {@code set}; an inline command-state
 * command (write side) therefore gets a copy, so a compound another thread already holds (an
 * owner-local function line, a loot NBT provider, an NBT text component) is never changed under
 * it. Fenced writers keep vanilla's in-place edit: no island runs then.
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
