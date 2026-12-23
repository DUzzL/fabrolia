package com.axalotl.fabrolia.common.mixin.entity.movement;

import it.unimi.dsi.fastutil.HashCommon;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.level.pathfinder.PathTypeCache;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * All islands of a level share this cache. Vanilla stores the position and its type in two arrays, so a search
 * could meet its own position together with the type that another island had found somewhere else. Here one array
 * element holds both. The slot of a position is the low end of its mixed bits, so the rest of them name it, and
 * the type fits into the bits that are left over.
 */
@Mixin(PathTypeCache.class)
public abstract class PathTypeCacheMixin {

    @Unique private static final long fabrolia$TYPE_BITS = 4095L;
    @Unique private static final PathType[] fabrolia$TYPES = PathType.values();

    @Shadow @Final private long[] positions;

    @Unique
    private static long fabrolia$name(long position) {
        return HashCommon.mix(position) & ~fabrolia$TYPE_BITS;
    }

    /** The type that the entry holds for this position; 0 means that it holds none. */
    @Unique
    private static int fabrolia$typeFor(long entry, long position) {
        long type = entry ^ fabrolia$name(position);
        return (type & ~fabrolia$TYPE_BITS) == 0L ? (int) type : 0;
    }

    @Redirect(method = "compute", at = @At(value = "FIELD", args = "array=set",
            target = "Lnet/minecraft/world/level/pathfinder/PathTypeCache;positions:[J"))
    private void fabrolia$noPositionAlone(long[] positions, int slot, long position) {
    }

    @Redirect(method = "compute", at = @At(value = "FIELD", args = "array=set",
            target = "Lnet/minecraft/world/level/pathfinder/PathTypeCache;"
                    + "pathTypes:[Lnet/minecraft/world/level/pathfinder/PathType;"))
    private void fabrolia$storeTogether(PathType[] types, int slot, PathType type,
                                        BlockGetter level, BlockPos pos, int index, long position) {
        this.positions[slot] = fabrolia$name(position) | type.ordinal() + 1;
    }

    /** The entry is read once, for its type. */
    @Redirect(method = "get", at = @At(value = "FIELD", args = "array=get",
            target = "Lnet/minecraft/world/level/pathfinder/PathTypeCache;positions:[J"))
    private long fabrolia$askTheEntry(long[] positions, int slot, int index, long position) {
        return position;
    }

    @Redirect(method = "get", at = @At(value = "FIELD", args = "array=get",
            target = "Lnet/minecraft/world/level/pathfinder/PathTypeCache;"
                    + "pathTypes:[Lnet/minecraft/world/level/pathfinder/PathType;"))
    private @Nullable PathType fabrolia$readTogether(PathType[] types, int slot, int index, long position) {
        int type = fabrolia$typeFor(this.positions[slot], position);
        return type == 0 ? null : fabrolia$TYPES[type - 1];
    }

    @Redirect(method = "invalidate", at = @At(value = "FIELD", args = "array=get",
            target = "Lnet/minecraft/world/level/pathfinder/PathTypeCache;positions:[J"))
    private long fabrolia$askTheEntryToForget(long[] positions, int slot, BlockPos pos) {
        return pos.asLong();
    }

    @Redirect(method = "invalidate", at = @At(value = "FIELD", args = "array=set",
            target = "Lnet/minecraft/world/level/pathfinder/PathTypeCache;"
                    + "pathTypes:[Lnet/minecraft/world/level/pathfinder/PathType;"))
    private void fabrolia$forgetTogether(PathType[] types, int slot, @Nullable PathType none, BlockPos pos) {
        if (fabrolia$typeFor(this.positions[slot], pos.asLong()) != 0) this.positions[slot] = 0L;
    }
}
