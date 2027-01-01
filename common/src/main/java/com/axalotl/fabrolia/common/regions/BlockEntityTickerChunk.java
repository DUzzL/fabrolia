package com.axalotl.fabrolia.common.regions;

import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.TickingBlockEntity;

/** Position proof of a LevelChunk-owned ticker; unrelated registrants use their live position. */
public interface BlockEntityTickerChunk {
    long LIVE_POSITION = Long.MIN_VALUE;

    long fabrolia$tickerChunk();

    static long stableChunk(TickingBlockEntity ticker) {
        if (ticker instanceof Bound bound) {
            BlockEntity blockEntity = bound.fabrolia$boundBlockEntity();
            if (PositionProof.STABLE.get(blockEntity.getClass())) {
                return ChunkPos.pack(blockEntity.getBlockPos());
            }
        }
        return LIVE_POSITION;
    }

    static void bindRemovedDelegate(TickingBlockEntity ticker) {
        PositionProof.removedDelegate = ticker;
    }

    static boolean removedDelegate(TickingBlockEntity ticker) {
        return ticker == PositionProof.removedDelegate;
    }

    interface Bound {
        BlockEntity fabrolia$boundBlockEntity();
    }

    final class PositionProof {
        private static volatile TickingBlockEntity removedDelegate;

        private static final ClassValue<Boolean> STABLE = new ClassValue<>() {
            @Override
            protected Boolean computeValue(Class<?> type) {
                try {
                    return type.getMethod("getBlockPos").getDeclaringClass() == BlockEntity.class
                            && type.getMethod("isRemoved").getDeclaringClass() == BlockEntity.class;
                } catch (NoSuchMethodException impossible) {
                    throw new AssertionError(impossible);
                }
            }
        };

        private PositionProof() {}
    }
}
