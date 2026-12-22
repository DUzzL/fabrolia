package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.mixin.server.ChunkMapTrackedEntityMixin;
import net.minecraft.server.level.ServerEntity;

import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.allocate;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.set;

/** The {@code ServerEntity} of a tracker that a test builds from the mixin class alone. */
final class TestServerEntity extends ServerEntity implements ServerEntityTrackerAccess {
    IslandTrackedEntityAccess tracker;

    private TestServerEntity() { super(null, null, null, false, null); }

    /** Vanilla's constructor creates the ServerEntity first, then the injected tail runs. */
    static TestServerEntity installIn(ChunkMapTrackedEntityMixin target) throws ReflectiveOperationException {
        TestServerEntity created = allocate(TestServerEntity.class);
        set(ChunkMapTrackedEntityMixin.class, target, "serverEntity", created);
        return created;
    }

    @Override public void fabrolia$bindTracker(IslandTrackedEntityAccess tracker) { this.tracker = tracker; }
    @Override public Object fabrolia$tracker() { return tracker; }
}
