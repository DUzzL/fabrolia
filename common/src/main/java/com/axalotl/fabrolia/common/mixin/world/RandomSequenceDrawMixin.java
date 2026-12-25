package com.axalotl.fabrolia.common.mixin.world;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Serializes draws from each shared server-wide {@code RandomSequence} on the underlying
 * {@code random} monitor so concurrent islands cannot read duplicate or torn Xoroshiro state.
 */
@Mixin(targets = "net.minecraft.world.RandomSequences$DirtyMarkingRandomSource")
public abstract class RandomSequenceDrawMixin {

    @Shadow @Final private RandomSource random;

    @WrapMethod(method = "fork")
    private RandomSource fabrolia$fork(Operation<RandomSource> original) {
        synchronized (this.random) { return original.call(); }
    }

    @WrapMethod(method = "forkPositional")
    private PositionalRandomFactory fabrolia$forkPositional(Operation<PositionalRandomFactory> original) {
        synchronized (this.random) { return original.call(); }
    }

    @WrapMethod(method = "setSeed")
    private void fabrolia$setSeed(long seed, Operation<Void> original) {
        synchronized (this.random) { original.call(seed); }
    }

    @WrapMethod(method = "nextInt()I")
    private int fabrolia$nextInt(Operation<Integer> original) {
        synchronized (this.random) { return original.call(); }
    }

    @WrapMethod(method = "nextInt(I)I")
    private int fabrolia$nextIntBound(int bound, Operation<Integer> original) {
        synchronized (this.random) { return original.call(bound); }
    }

    @WrapMethod(method = "nextLong")
    private long fabrolia$nextLong(Operation<Long> original) {
        synchronized (this.random) { return original.call(); }
    }

    @WrapMethod(method = "nextBoolean")
    private boolean fabrolia$nextBoolean(Operation<Boolean> original) {
        synchronized (this.random) { return original.call(); }
    }

    @WrapMethod(method = "nextFloat")
    private float fabrolia$nextFloat(Operation<Float> original) {
        synchronized (this.random) { return original.call(); }
    }

    @WrapMethod(method = "nextDouble")
    private double fabrolia$nextDouble(Operation<Double> original) {
        synchronized (this.random) { return original.call(); }
    }

    @WrapMethod(method = "nextGaussian")
    private double fabrolia$nextGaussian(Operation<Double> original) {
        synchronized (this.random) { return original.call(); }
    }
}
