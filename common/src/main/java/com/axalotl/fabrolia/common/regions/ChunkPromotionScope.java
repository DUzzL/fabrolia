package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;

/** Main's reentrant view during a ModernFix FULL promotion. Never publish it to a worker future. */
public final class ChunkPromotionScope implements AutoCloseable {
    private static final ThreadLocal<ChunkPromotionScope> CURRENT = new ThreadLocal<>();

    private final ChunkPromotionScope previous;
    private final ServerLevel level;
    private final long position;
    private LevelChunk promoting;

    public ChunkPromotionScope(ServerLevel level, long position) {
        this.previous = CURRENT.get();
        this.level = level;
        this.position = position;
        CURRENT.set(this);
    }

    public static void exposeToOwner(LevelChunk chunk) {
        ChunkPromotionScope scope = CURRENT.get();
        if (scope == null || chunk.getLevel() != scope.level || chunk.getPos().pack() != scope.position) {
            throw new IllegalStateException("ModernFix published a chunk outside its FULL promotion");
        }
        scope.promoting = chunk;
    }

    public static LevelChunk lookup(ServerLevel level, long position) {
        for (ChunkPromotionScope scope = CURRENT.get(); scope != null; scope = scope.previous) {
            if (scope.level == level && scope.position == position) return scope.promoting;
        }
        return null;
    }

    @Override
    public void close() {
        if (previous == null) CURRENT.remove();
        else CURRENT.set(previous);
    }
}
