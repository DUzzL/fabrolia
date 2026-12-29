package com.axalotl.fabrolia.common.mixin.world;

import com.axalotl.fabrolia.common.utils.StructureDataFixIsolation;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.datafixers.DSL;
import com.mojang.datafixers.DataFixer;
import com.mojang.serialization.Dynamic;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.util.datafix.fixes.References;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(DataFixTypes.class)
public abstract class StructureDataFixMixin {
    @WrapOperation(method = "update(Lcom/mojang/datafixers/DataFixer;Lcom/mojang/serialization/Dynamic;II)Lcom/mojang/serialization/Dynamic;",
            at = @At(value = "INVOKE", target = "Lcom/mojang/datafixers/DataFixer;update(Lcom/mojang/datafixers/DSL$TypeReference;Lcom/mojang/serialization/Dynamic;II)Lcom/mojang/serialization/Dynamic;"))
    private <T> Dynamic<T> fabrolia$upgradeStructureOffWorker(DataFixer fixer, DSL.TypeReference type, Dynamic<T> input,
                                                              int fromVersion, int toVersion,
                                                              Operation<Dynamic<T>> original) {
        // Current data needs no rewrite, so vanilla's own templates stay where they are.
        if (type != References.STRUCTURE || fromVersion >= toVersion) {
            return original.call(fixer, type, input, fromVersion, toVersion);
        }
        return StructureDataFixIsolation.offWorker(() -> original.call(fixer, type, input, fromVersion, toVersion));
    }
}
