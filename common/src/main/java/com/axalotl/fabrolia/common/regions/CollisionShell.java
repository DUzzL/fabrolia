package com.axalotl.fabrolia.common.regions;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;

import java.util.function.Predicate;

/** A vanilla block collision cursor includes a one-block shell around the query.
 * A face can contribute only an oversized shape; an edge only a moving piston. */
public final class CollisionShell {
    private static final Predicate<BlockState> REACHES_INSIDE = state -> state == null
            || state.getClass() != BlockState.class || state.hasLargeCollisionShape() || state.is(Blocks.MOVING_PISTON);

    private CollisionShell() {}

    public interface Cursor {
        void fabrolia$skipShell(LevelChunk chunk, BlockPos last);
    }

    /** Jump only over complete shell spans. Leave the first and last non-corners to vanilla:
     * they populate its chunk cache and preserve the final value of the borrowed mutable pos. */
    public static int nextIndex(int index, int x, int y, int z, int width, int height, int depth) {
        if (index == 2) return width * (height + 1) + 1;
        if (x != width - 2 || y == 0 || y >= height - 1 || z == 0 || z >= depth - 1) return index;
        if (y < height - 2) return index + 2;
        return z < depth - 2 ? index + width * 2 + 2 : width * height * depth - 2;
    }

    /** Recheck after each interior row: even a shape callback can have changed the next block. */
    public static boolean canSkip(LevelChunk chunk, BlockPos last, int minY, int maxY) {
        if (!(Thread.currentThread() instanceof RegionWorkerThread worker)) return false;
        var scope = worker.exclusiveEntityPhase;
        if (scope == null || !scope.ownsTarget(chunk.getLevel(), last)) return false;
        LevelChunkSection[] sections = chunk.getSections();
        int first = Math.max(0, chunk.getSectionIndex(minY));
        int limit = Math.min(sections.length - 1, chunk.getSectionIndex(maxY));
        for (int i = first; i <= limit; i++) {
            LevelChunkSection section = sections[i];
            if (section.getClass() != LevelChunkSection.class) return false;
            if (section.hasOnlyAir()) continue;
            // Avoid scanning high-cardinality palettes for short gaps.
            var states = section.getStates();
            if (states.getClass() != PalettedContainer.class || states.bitsPerEntry() > 4
                    || states.maybeHas(REACHES_INSIDE)) return false;
        }
        return true;
    }
}
