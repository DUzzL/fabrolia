package com.axalotl.fabrolia.common.utils;

import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.entity.ai.village.poi.PoiRecord;
import net.minecraft.world.level.ChunkPos;

import java.util.Optional;
import java.util.function.Supplier;

/**
 * Shared 64-stripe write monitors for POI mutations across vanilla and Lithium paths.
 * Stripes are keyed by the record's chunk (not the query center) so take and release serialize
 * on the same monitor. Single-stripe rule: never acquire a second stripe while holding one.
 */
public final class PoiStripes {

    private static final Object[] STRIPES = new Object[64];

    static {
        for (int i = 0; i < STRIPES.length; i++) {
            STRIPES[i] = new Object();
        }
    }

    private PoiStripes() {
    }

    public static Object stripe(int chunkX, int chunkZ) {
        int h = (chunkX * 31 + chunkZ) & (STRIPES.length - 1);
        return STRIPES[h];
    }

    /** Pins column residency before taking the chunk stripe (never nests loadLock inside stripe). */
    public static <T> T mutateColumn(FabroliaPoiLoadGate storage, int chunkX, int chunkZ, Supplier<T> body) {
        return storage.fabrolia$acquirePoiColumn(ChunkPos.pack(chunkX, chunkZ), () -> {
            synchronized (stripe(chunkX, chunkZ)) {
                return body.get();
            }
        });
    }

    /**
     * Atomically verifies {@code record} is still resident at its position and acquires a ticket
     * under its chunk stripe (honouring {@code acquireTicket()}'s boolean return).
     */
    public static Optional<BlockPos> takeTicketAtomically(FabroliaPoiLoadGate storage, PoiRecord record) {
        BlockPos pos = record.getPos();
        return mutateColumn(storage, pos.getX() >> 4, pos.getZ() >> 4, () -> {
            // Re-check against the resident snapshot so an unloaded/replaced record is never mutated.
            Optional<PoiSectionReadSnapshot> section = storage.fabrolia$portalSectionSnapshot(SectionPos.asLong(pos));
            if (section == null || section.isEmpty() || section.get().recordAt(pos) != record) {
                return Optional.empty();
            }
            return record.acquireTicket() ? Optional.of(pos) : Optional.empty();
        });
    }
}
