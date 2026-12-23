package com.axalotl.fabrolia.common.mixin.world;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import it.unimi.dsi.fastutil.longs.Long2BooleanFunction;
import it.unimi.dsi.fastutil.longs.Long2BooleanMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureCheck;
import net.minecraft.world.level.levelgen.structure.StructureCheckResult;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

import java.util.Map;
import java.util.function.Function;

/**
 * Islands look for structures too (a cartographer's new map, an ender eye, a dolphin) while the server thread
 * reports the starts of new chunks. All of them share this object. Its three collections are only touched under
 * its monitor, which is never held while a chunk is read or a structure is tried out: that takes milliseconds.
 */
@Mixin(StructureCheck.class)
public abstract class StructureCheckMixin {

    @Shadow @Final private Climate.Sampler climateSampler;

    @WrapMethod(method = "storeFullResults")
    private void fabrolia$storeAlone(long pos, Object2IntMap<Structure> starts, Operation<Void> original) {
        synchronized (this) {
            original.call(pos, starts);
        }
    }

    @WrapMethod(method = "incrementReference")
    private void fabrolia$countAlone(ChunkPos pos, Structure structure, Operation<Void> original) {
        synchronized (this) {
            original.call(pos, structure);
        }
    }

    /** The counts of a chunk change in place. */
    @WrapMethod(method = "checkStructureInfo")
    private StructureCheckResult fabrolia$readCountsAlone(Object2IntMap<Structure> counts, Structure structure,
                                                          boolean unreferenced,
                                                          Operation<StructureCheckResult> original) {
        synchronized (this) {
            return original.call(counts, structure, unreferenced);
        }
    }

    @WrapOperation(method = "checkStart", at = @At(value = "INVOKE",
            target = "Lit/unimi/dsi/fastutil/longs/Long2ObjectMap;get(J)Ljava/lang/Object;"))
    private Object fabrolia$getAlone(Long2ObjectMap<?> loaded, long pos, Operation<Object> original) {
        synchronized (this) {
            return original.call(loaded, pos);
        }
    }

    @WrapOperation(method = "checkStart", at = {
            @At(value = "INVOKE", target = "Lit/unimi/dsi/fastutil/longs/LongSet;contains(J)Z"),
            @At(value = "INVOKE", target = "Lit/unimi/dsi/fastutil/longs/LongSet;add(J)Z")})
    private boolean fabrolia$useEmptyChunksAlone(LongSet empty, long pos, Operation<Boolean> original) {
        synchronized (this) {
            return original.call(empty, pos);
        }
    }

    @WrapOperation(method = "checkStart", at = @At(value = "INVOKE",
            target = "Lit/unimi/dsi/fastutil/longs/LongSet;size()I"))
    private int fabrolia$countEmptyChunksAlone(LongSet empty, Operation<Integer> original) {
        synchronized (this) {
            return original.call(empty);
        }
    }

    @WrapOperation(method = "checkStart", at = @At(value = "INVOKE",
            target = "Lit/unimi/dsi/fastutil/longs/LongSet;clear()V"))
    private void fabrolia$clearEmptyChunksAlone(LongSet empty, Operation<Void> original) {
        synchronized (this) {
            original.call(empty);
        }
    }

    @WrapOperation(method = "checkStart", at = @At(value = "INVOKE",
            target = "Ljava/util/Map;computeIfAbsent(Ljava/lang/Object;Ljava/util/function/Function;)"
                    + "Ljava/lang/Object;"))
    private Object fabrolia$findChecksAlone(Map<?, ?> checks, Object structure, Function<?, ?> create,
                                            Operation<Object> original) {
        synchronized (this) {
            return original.call(checks, structure, create);
        }
    }

    /** Vanilla's map looks for a free slot, tries the structure out and then fills that slot. */
    @WrapOperation(method = "checkStart", at = @At(value = "INVOKE",
            target = "Lit/unimi/dsi/fastutil/longs/Long2BooleanMap;"
                    + "computeIfAbsent(JLit/unimi/dsi/fastutil/longs/Long2BooleanFunction;)Z"))
    private boolean fabrolia$tryOutsideTheMonitor(Long2BooleanMap checks, long pos, Long2BooleanFunction tryOut,
                                                  Operation<Boolean> original) {
        synchronized (this) {
            if (checks.containsKey(pos)) return checks.get(pos);
        }
        boolean fits = tryOut.get(pos);
        synchronized (this) {
            return original.call(checks, pos, (Long2BooleanFunction) key -> fits);
        }
    }

    /** The one climate sampler of the level keeps its last results, and two threads would mix them up. */
    @WrapMethod(method = "canCreateStructure")
    private boolean fabrolia$sampleAlone(ChunkPos pos, Structure structure, Operation<Boolean> original) {
        synchronized (this.climateSampler) {
            return original.call(pos, structure);
        }
    }
}
