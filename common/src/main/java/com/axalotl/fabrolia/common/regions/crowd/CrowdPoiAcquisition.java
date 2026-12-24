package com.axalotl.fabrolia.common.regions.crowd;

import com.axalotl.fabrolia.common.utils.FabroliaPoiLoadGate;
import com.axalotl.fabrolia.common.utils.PoiStripes;
import net.minecraft.core.GlobalPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.MemoryStatus;
import net.minecraft.world.entity.ai.village.poi.PoiRecord;
import net.minecraft.world.level.Level;

public final class CrowdPoiAcquisition {
    private CrowdPoiAcquisition() {
    }

    /** Caller holds the crowd stop across this commit and any competing job-site transfer. */
    public static boolean commit(Brain<?> brain, MemoryModuleType<GlobalPos> memory,
            FabroliaPoiLoadGate storage, PoiRecord candidate, ResourceKey<Level> dimension) {
        if (!brain.checkMemory(memory, MemoryStatus.VALUE_ABSENT)
                || (memory == MemoryModuleType.POTENTIAL_JOB_SITE && brain.hasMemoryValue(MemoryModuleType.JOB_SITE))) {
            return false;
        }
        if (PoiStripes.takeTicketAtomically(storage, candidate).isEmpty()) return false;
        brain.setMemory(memory, GlobalPos.of(dimension, candidate.getPos()));
        return true;
    }
}
