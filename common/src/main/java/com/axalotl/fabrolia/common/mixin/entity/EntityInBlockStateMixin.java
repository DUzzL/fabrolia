package com.axalotl.fabrolia.common.mixin.entity;

import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.util.Objects;

/**
 * Makes Entity's lazy feet-block cache coherent across threads without holding the monitor during
 * {@code Level.getBlockState} (which can wait on main's chunk bridge while main teleports the entity).
 * Warm hits read volatile {@code fabrolia$publishedInBlockState} lock-free; misses snapshot position,
 * level, and revision under {@code fabrolia$inBlockStateLock}, compute outside it, and retry if stale.
 * {@code setPosRaw} publishes {@code blockPosition} and invalidates atomically, consuming the trailing
 * vanilla null write. Priority 900 applies before Lithium so Lithium binds to the single lookup call here.
 */
@Mixin(value = Entity.class, priority = 900)
public abstract class EntityInBlockStateMixin {

    @Shadow
    private BlockState inBlockState;
    @Shadow
    private BlockPos blockPosition;
    @Shadow
    private Level level;

    @Unique
    private final Object fabrolia$inBlockStateLock = new Object();
    @Unique
    private long fabrolia$inBlockStateRevision;
    @Unique
    private volatile BlockState fabrolia$publishedInBlockState;

    /**
     * @author Fabrolia
     * @reason Read cache hits without locking; keep miss lookups outside the monitor.
     */
    @Overwrite
    public BlockState getInBlockState() {
        BlockState hit = this.fabrolia$publishedInBlockState;
        if (hit != null) return hit;

        while (true) {
            BlockPos position;
            Level level;
            long revision;
            synchronized (fabrolia$inBlockStateLock) {
                BlockState state = this.inBlockState;
                if (state != null) {
                    return state;
                }
                position = this.blockPosition;
                level = this.level;
                revision = this.fabrolia$inBlockStateRevision;
            }

            BlockState computed = Objects.requireNonNull(
                    level.getBlockState(position),
                    "Level.getBlockState returned null for Entity.getInBlockState");

            synchronized (fabrolia$inBlockStateLock) {
                if (this.fabrolia$inBlockStateRevision != revision || this.level != level) {
                    continue;
                }
                BlockState state = this.inBlockState;
                if (state == null) {
                    this.inBlockState = computed;
                    this.fabrolia$publishedInBlockState = computed;
                    state = computed;
                }
                return state;
            }
        }
    }

    @Redirect(method = "setLevel", at = @At(value = "FIELD",
            target = "Lnet/minecraft/world/entity/Entity;level:Lnet/minecraft/world/level/Level;",
            opcode = Opcodes.PUTFIELD), require = 1)
    private void fabrolia$publishLevelAndInvalidate(Entity instance, Level newLevel) {
        synchronized (fabrolia$inBlockStateLock) {
            this.fabrolia$publishedInBlockState = null;
            this.level = newLevel;
            this.inBlockState = null;
            this.fabrolia$inBlockStateRevision++;
        }
    }

    @Redirect(method = "setPosRaw", at = @At(value = "FIELD",
            target = "Lnet/minecraft/world/entity/Entity;blockPosition:Lnet/minecraft/core/BlockPos;",
            opcode = Opcodes.PUTFIELD), require = 1)
    private void fabrolia$publishBlockPositionAndInvalidate(Entity instance, BlockPos position) {
        synchronized (fabrolia$inBlockStateLock) {
            this.fabrolia$publishedInBlockState = null;
            this.blockPosition = position;
            this.inBlockState = null;
            this.fabrolia$inBlockStateRevision++;
        }
    }

    /** Already invalidated atomically with blockPosition above; replaying would clobber a newer fill. */
    @Redirect(method = "setPosRaw", at = @At(value = "FIELD",
            target = "Lnet/minecraft/world/entity/Entity;inBlockState:Lnet/minecraft/world/level/block/state/BlockState;",
            opcode = Opcodes.PUTFIELD), require = 1)
    private void fabrolia$consumeRelocatedSetPosInvalidation(Entity instance, BlockState value) {
        if (value != null) {
            throw new IllegalStateException("setPosRaw inBlockState invalidation became non-null");
        }
    }

    @Redirect(method = "baseTick", at = @At(value = "FIELD",
            target = "Lnet/minecraft/world/entity/Entity;inBlockState:Lnet/minecraft/world/level/block/state/BlockState;",
            opcode = Opcodes.PUTFIELD), require = 1)
    private void fabrolia$serializeBaseTickInBlockStateInvalidation(Entity instance, BlockState value) {
        synchronized (fabrolia$inBlockStateLock) {
            this.fabrolia$publishedInBlockState = value;
            this.inBlockState = value;
            this.fabrolia$inBlockStateRevision++;
        }
    }
}
