package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.mixin.server.ChunkMapTrackedEntityMixin;
import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import net.minecraft.server.level.ServerEntity;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import static org.junit.jupiter.api.Assertions.assertSame;

/** Supplies the constructor-owned publisher when running the pairing mixin without Knot. */
final class PairingTestPublisher extends ServerEntity implements ServerEntityTrackingAccess {
    private IslandTrackedEntityAccess owner;

    private PairingTestPublisher() {
        super(null, null, null, false, null);
    }

    static void initialize(ChunkMapTrackedEntityMixin tracker) throws Exception {
        var publisher = TestUnsafe.allocate(PairingTestPublisher.class);
        TestUnsafe.field(ChunkMapTrackedEntityMixin.class, "serverEntity").set(tracker, publisher);
        TestUnsafe.invoke(ChunkMapTrackedEntityMixin.class.getDeclaredMethod(
                "fabrolia$initializeIslandTrackingState", CallbackInfo.class), tracker,
                new CallbackInfo("<init>", false));
        assertSame(tracker, publisher.fabrolia$publicationOwner());
    }

    @Override public void fabrolia$bindPublicationTracker(IslandTrackedEntityAccess tracker) {
        owner = tracker;
    }

    @Override public Object fabrolia$publicationOwner() {
        return owner;
    }
}
