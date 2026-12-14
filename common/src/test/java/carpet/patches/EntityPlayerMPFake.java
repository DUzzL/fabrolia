package carpet.patches;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.regions.EntityTickLease;
import net.minecraft.server.level.ServerPlayer;

/**
 * Test stand-in with Carpet's exact class name: Fabrolia recognises a Carpet fake player by that
 * name ({@code AsyncIslandPlayerTicks.isCarpetFake}). Carpet itself is not on the test classpath.
 * Like the real one it ticks through {@code doTick} and never through its listener's
 * {@code tickPlayer}. Created with {@code Unsafe.allocateInstance} by the tests.
 */
public final class EntityPlayerMPFake extends ServerPlayer implements ParallelProcessor.TickGuard {
    public EntityTickLease lease;

    private EntityPlayerMPFake() {
        super(null, null, null, null);
    }

    @Override public boolean hasDisconnected() { return false; }
    @Override public EntityTickLease fabrolia$tickLease() { return lease; }
    @Override public byte fabrolia$getSyncCache() { return 0; }
    @Override public void fabrolia$setSyncCache(byte value) {}
}
