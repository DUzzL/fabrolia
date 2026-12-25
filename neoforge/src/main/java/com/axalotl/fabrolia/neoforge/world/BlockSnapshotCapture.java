package com.axalotl.fabrolia.neoforge.world;

import net.minecraft.world.level.Level;
import net.neoforged.neoforge.common.util.BlockSnapshot;

import java.util.ArrayList;

/**
 * Per-thread replacement for NeoForge's three unsynchronized {@code Level} block-snapshot fields
 * ({@code captureBlockSnapshots}, {@code capturedBlockSnapshots}, {@code restoringBlockSnapshots}),
 * so concurrent islands do not capture, suppress, or replay each other's writes.
 * All NeoForge accesses are redirected here by {@code neoforge.mixin.world}.
 */
public final class BlockSnapshotCapture {
    public boolean capturing;
    public boolean restoring;
    public final ArrayList<BlockSnapshot> captured = new ArrayList<>();

    /** Implemented on {@code Level} by {@code LevelBlockSnapshotCaptureMixin}. */
    public interface Holder {
        BlockSnapshotCapture fabrolia$blockSnapshotCapture();
    }

    public static BlockSnapshotCapture of(Level level) {
        return ((Holder) level).fabrolia$blockSnapshotCapture();
    }
}
