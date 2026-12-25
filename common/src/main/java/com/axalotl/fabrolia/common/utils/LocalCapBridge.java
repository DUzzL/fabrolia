package com.axalotl.fabrolia.common.utils;

import com.axalotl.fabrolia.api.spawn.FabroliaLocalCapView;
import com.axalotl.fabrolia.common.regions.FailStops;
import net.minecraft.server.level.ServerLevel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pluggable native provider (Rustmi) for the local per-player mob cap ({@code LocalMobCapCalculator});
 * the global cap stays in Java. Absent or declining providers fall back to Java; exceptions after
 * provider entry propagate through the tick. Return conventions: {@code buildArena} returns &gt;0 or
 * 0 to decline; {@code canSpawn}/{@code tryReservePack} return 1 allowed, 0 capped, -1 failure.
 */
public final class LocalCapBridge {

    private static final Logger LOGGER = LoggerFactory.getLogger(LocalCapBridge.class);

    public interface Provider {
        long buildArena(ServerLevel level, long[] mobChunks, int[] mobCategories, int mobCount);

        int canSpawn(long handle, int categoryOrdinal, int chunkX, int chunkZ);

        void addMob(long handle, int categoryOrdinal, int chunkX, int chunkZ);

        /** Called once with no active readers (possibly on the last reader thread); never retried. */
        void free(long handle);

        /** Required true to build an arena while pack reservation is enabled. */
        default boolean supportsPackReservation() {
            return false;
        }

        /** Atomic check+reserve of {@code count} slots on every near player (1 ok, 0 full, -1 error). */
        default int tryReservePack(long handle, int categoryOrdinal, int chunkX, int chunkZ, int count) {
            return -1;
        }

        /** Returns an unconsumed reservation from {@link #tryReservePack}. */
        default void releasePack(long handle, int categoryOrdinal, int chunkX, int chunkZ, int count) {
        }
    }

    /**
     * One native arena and its creating provider. Close and reader admission share one CAS word
     * so readers either register before close or refuse entry without per-call lease objects.
     */
    public static final class Arena implements FabroliaLocalCapView.NativeArena {
        private static final int CLOSED = 1 << 31;
        private static final int DEFERRED = 1 << 30;
        private static final int FREE_ENTERED = 1 << 29;
        private static final int READERS = FREE_ENTERED - 1;

        private final Provider creator;
        private final long handle;
        private final AtomicInteger state = new AtomicInteger();
        private volatile Throwable retirementPrimary;

        public Arena(Provider creator, long handle) {
            this.creator = Objects.requireNonNull(creator);
            if (handle == 0L) throw new IllegalArgumentException("absent native arena");
            this.handle = handle;
        }

        @Override
        public boolean tryAcquire() {
            int observed = state.get();
            while ((observed & CLOSED) == 0) {
                if ((observed & READERS) == READERS) {
                    throw new IllegalStateException("native arena reader overflow");
                }
                if (state.compareAndSet(observed, observed + 1)) return true;
                observed = state.get();
            }
            return false;
        }

        public void close() {
            setFlag(CLOSED);
        }

        /** Returns false only while an announced reader still owns the allocation. */
        public boolean freeIfQuiescent() {
            int observed = state.get();
            for (;;) {
                if ((observed & CLOSED) == 0) {
                    throw new IllegalStateException("cannot free an open native arena");
                }
                if ((observed & FREE_ENTERED) != 0) return true;
                if ((observed & READERS) != 0) return false;
                if (state.compareAndSet(observed, observed | FREE_ENTERED)) {
                    creator.free(handle);
                    return true;
                }
                observed = state.get();
            }
        }

        /** Hand off reclamation after a bounded wait, including the last-reader race. */
        public void deferFree(Throwable primary) {
            if ((state.get() & (DEFERRED | FREE_ENTERED)) != 0) return;
            retirementPrimary = primary;
            setFlag(CLOSED | DEFERRED);
            freeIfQuiescent();
        }

        private void setFlag(int flag) {
            int observed = state.get();
            while (!state.compareAndSet(observed, observed | flag)) {
                observed = state.get();
            }
        }

        @Override
        public void release(Throwable primary) {
            int remaining = state.decrementAndGet();
            if ((remaining & (DEFERRED | READERS)) == DEFERRED) {
                if (retirementPrimary != null) {
                    if (primary != null && primary != retirementPrimary) {
                        try {
                            retirementPrimary.addSuppressed(primary);
                        } catch (Throwable ignored) {
                            // The retirement winner remains primary even if diagnostics fail.
                        }
                    }
                    primary = retirementPrimary;
                }
                try {
                    freeIfQuiescent();
                } catch (Throwable cleanup) {
                    if (primary == null) FailStops.<RuntimeException>rethrow(cleanup);
                    if (cleanup != primary) {
                        try {
                            primary.addSuppressed(cleanup);
                        } catch (Throwable ignored) {
                            // Cleanup cannot replace the exact entered operation failure.
                        }
                    }
                }
            }
        }

        @Override public long handle() { return handle; }
        @Override public int canSpawn(int category, int x, int z) {
            return creator.canSpawn(handle, category, x, z);
        }
        @Override public void addMob(int category, int x, int z) {
            creator.addMob(handle, category, x, z);
        }
        @Override public int tryReservePack(int category, int x, int z, int count) {
            return creator.tryReservePack(handle, category, x, z, count);
        }
        @Override public void releasePack(int category, int x, int z, int count) {
            creator.releasePack(handle, category, x, z, count);
        }
    }


    private static volatile Provider provider;

    private LocalCapBridge() {}

    /** Last registration wins for future builds. Existing arenas retain their creator. */
    public static void register(Provider p) {
        provider = p;
        LOGGER.info("Local mob-cap provider registered: {}", p.getClass().getName());
    }

    /** The provider, or {@code null} when absent (callers use the Java {@code LocalMobCapCalculator}). */
    public static Provider provider() {
        return provider;
    }

}
