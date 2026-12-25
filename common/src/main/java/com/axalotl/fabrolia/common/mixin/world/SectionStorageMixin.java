package com.axalotl.fabrolia.common.mixin.world;

import com.axalotl.fabrolia.api.fastutil.ConcurrentLongLinkedOpenHashSet;
import com.axalotl.fabrolia.api.fastutil.LockedLong2ObjectMap;
import com.axalotl.fabrolia.api.fastutil.Long2ObjectConcurrentHashMap;
import com.axalotl.fabrolia.common.regions.IslandCommands;
import com.axalotl.fabrolia.common.utils.FabroliaPoiLoadGate;
import com.axalotl.fabrolia.common.utils.FabroliaPoiSectionReadAccess;
import com.axalotl.fabrolia.common.utils.PoiChunkLoadFence;
import com.axalotl.fabrolia.common.utils.PoiSectionReadSnapshot;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.SectionStorage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Fine-grained concurrency for {@link SectionStorage}. Wraps {@code storage} in {@link LockedLong2ObjectMap}
 * at {@code <init>} RETURN ({@code order = Integer.MAX_VALUE}) so Lithium's listener map stays intact inside
 * the write lock, uses {@link PoiChunkLoadFence} to serialize per-chunk unpacks against loads/unloads, and
 * drains {@code dirtyChunks} via {@code removeFirstLong()} so concurrent {@code setDirty} calls are not lost.
 * Lock order: {@code STRIPE[64] > DT > loadLock > storageRW > {PoiSection, PoiRecord}}.
 * Invariants: DT is never taken under lower locks (deferred via {@code PoiDistanceTrackerMixin});
 * {@code loadLock}/{@code storageRW} holders never take PoiSection/PoiRecord monitors ({@code pack}/reads stay
 * monitor-free so {@code PS -> storageRW.read} cannot cycle); {@code storageRW} is never held into {@code
 * unpackChunk}/{@code loadLock}.
 */
@Mixin(value = SectionStorage.class, priority = 2000)
public abstract class SectionStorageMixin<R, P> implements AutoCloseable, FabroliaPoiLoadGate {

    @Unique
    private static final Logger fabrolia$LOGGER = LoggerFactory.getLogger("Fabrolia/PoiStorage");

    @Unique
    private static final AtomicBoolean fabrolia$STRUCTURES_LOGGED = new AtomicBoolean();

    /** No initializer: wrapped at {@code <init>} RETURN in {@link #fabrolia$wrapStorage} after Lithium's inject. */
    @Mutable
    @Shadow
    @Final
    private Long2ObjectMap<Optional<R>> storage;

    @Shadow final private LongLinkedOpenHashSet dirtyChunks = new ConcurrentLongLinkedOpenHashSet();

    @Shadow final private Long2ObjectMap<CompletableFuture<Optional<SectionStorage.PackedChunk<P>>>> pendingLoads = new Long2ObjectConcurrentHashMap<>();

    @Shadow final private LongSet loadedChunks = new ConcurrentLongLinkedOpenHashSet();

    @Shadow @Final private Object loadLock;

    @Shadow protected abstract void writeChunk(ChunkPos chunkPos);
    @Shadow protected abstract void unpackPendingLoads();
    @Shadow protected abstract void unpackChunk(ChunkPos chunkPos);
    @Shadow protected abstract boolean outsideStoredRange(long sectionKey);
    @Shadow protected abstract Optional<R> getOrLoad(long sectionKey);

    @Unique
    private final PoiChunkLoadFence fabrolia$loadFence = new PoiChunkLoadFence();

    /** Wraps the final map installed by earlier {@code <init>} injectors (Lithium's listening map or vanilla's). */
    @Inject(method = "<init>", at = @At("RETURN"), order = Integer.MAX_VALUE)
    private void fabrolia$wrapStorage(CallbackInfo ci) {
        if (!(this.storage instanceof LockedLong2ObjectMap)) {
            this.storage = new LockedLong2ObjectMap<>(this.storage);
        }
    }

    @Override
    public <T> T fabrolia$acquirePoiColumn(long chunkKey, Supplier<T> body) {
        return this.fabrolia$loadFence.acquire(this.loadLock, chunkKey, body);
    }

    @WrapMethod(method = "close")
    private void fabrolia$closePoiStorage(Operation<Void> original) {
        try {
            original.call();
        } finally {
            // Shutdown has flushed storage; discard delayed unloads so nothing re-enters closed IO.
            this.fabrolia$loadFence.discardUnloads(this.loadLock);
        }
    }

    @WrapMethod(method = "getOrCreate")
    private R fabrolia$acquireCreatedSection(long sectionKey, Operation<R> original) {
        if (this.outsideStoredRange(sectionKey)) return original.call(sectionKey);
        long chunkKey = ChunkPos.pack(SectionPos.x(sectionKey), SectionPos.z(sectionKey));
        return this.fabrolia$acquirePoiColumn(chunkKey, () -> original.call(sectionKey));
    }

    @Override
    public void fabrolia$unloadPoiColumn(long chunkKey, Runnable body) {
        this.fabrolia$loadFence.unload(this.loadLock, chunkKey, this::fabrolia$pendingPoiRead, body);
    }

    @Override
    public void fabrolia$beginPoiResidency(long chunkKey) {
        this.fabrolia$loadFence.cancelUnload(this.loadLock, chunkKey);
    }

    @Unique
    private boolean fabrolia$pendingPoiRead(long chunkKey) {
        CompletableFuture<?> pending = this.pendingLoads.get(chunkKey);
        return pending != null && !pending.isDone();
    }

    @WrapMethod(method = "getOrLoad")
    private Optional<R> fabrolia$acquireSectionResult(long sectionKey, Operation<Optional<R>> original) {
        if (this.outsideStoredRange(sectionKey)) return original.call(sectionKey);
        long chunkKey = ChunkPos.pack(SectionPos.x(sectionKey), SectionPos.z(sectionKey));
        return this.fabrolia$acquirePoiColumn(chunkKey, () -> {
            // Ensure any in-flight unpack finishes before reading a newly published section.
            this.unpackChunk(ChunkPos.unpack(chunkKey));
            return original.call(sectionKey);
        });
    }

    @Override
    public Optional<PoiSectionReadSnapshot> fabrolia$portalSectionSnapshot(long sectionKey) {
        long chunkKey = SectionPos.of(sectionKey).chunk().pack();
        synchronized (this.loadLock) {
            if (this.fabrolia$loadFence.isInFlight(chunkKey)) return null;
            Optional<R> section = this.storage.get(sectionKey);
            if (section == null) return null;
            return section.map(value -> ((FabroliaPoiSectionReadAccess) value).fabrolia$poiReadSnapshot());
        }
    }

    @Override
    public void fabrolia$materializePortalColumn(ChunkPos chunk, int sectionY) {
        // The caller has observed prefetch completion and owns Main exclusion.
        this.getOrLoad(SectionPos.of(chunk, sectionY).asLong());
    }

    /**
     * Per-chunk handshake so concurrent unpack losers wait for the winner without holding {@code loadLock} across disk
     * IO.
     */
    @WrapMethod(method = "unpackChunk(Lnet/minecraft/world/level/ChunkPos;)V")
    private void fabrolia$unpackHandshake(ChunkPos chunkPos, Operation<Void> original) {
        this.fabrolia$loadFence.runExclusively(this.loadLock, chunkPos.pack(),
                this.loadedChunks::contains, () -> original.call(chunkPos));
    }

    /**
     * Skips entries owned by an in-flight unpack winner during {@code unpackPendingLoads} (under {@code loadLock})
     * by returning an uncompleted future so vanilla's {@code getNow(null)} leaves the winner to finish.
     */
    @WrapOperation(
            method = "unpackPendingLoads",
            at = @At(value = "INVOKE",
                    target = "Lit/unimi/dsi/fastutil/longs/Long2ObjectMap$Entry;getValue()Ljava/lang/Object;",
                    remap = false))
    private Object fabrolia$skipWinnersLoads(Long2ObjectMap.Entry<?> entry, Operation<Object> original) {
        if (this.fabrolia$loadFence.isInFlight(entry.getLongKey())) {
            return new CompletableFuture<>();
        }
        return original.call(entry);
    }

    /**
     * Drains {@code dirtyChunks} via {@code removeFirstLong} so concurrent {@code setDirty} calls are never lost to
     * {@code clear()}.
     */
    @WrapMethod(method = "flushAll")
    private void fabrolia$drainFlushAll(Operation<Void> original) {
        while (!this.dirtyChunks.isEmpty()) {
            long pos;
            try {
                pos = this.dirtyChunks.removeFirstLong();
            } catch (NoSuchElementException raced) {
                break;
            }
            this.writeChunk(ChunkPos.unpack(pos));
        }
    }

    /**
     * Same {@code removeFirstLong} drain as {@code flushAll}, bounded by {@code haveTime}, then pending unpacks and
     * unloads.
     */
    @WrapMethod(method = "tick")
    private void fabrolia$drainTick(BooleanSupplier haveTime, Operation<Void> original) {
        fabrolia$assertConcurrentStructuresOnce();
        while (haveTime.getAsBoolean() && !this.dirtyChunks.isEmpty()) {
            long pos;
            try {
                pos = this.dirtyChunks.removeFirstLong();
            } catch (NoSuchElementException raced) {
                break;
            }
            this.writeChunk(ChunkPos.unpack(pos));
        }
        this.unpackPendingLoads();
        this.fabrolia$loadFence.drainUnloads(this.loadLock, this::fabrolia$pendingPoiRead);
    }

    /**
     * One-shot runtime check at first {@code tick} (after all constructor injectors) that our concurrent structures
     * were not defeated.
     */
    @Unique
    private void fabrolia$assertConcurrentStructuresOnce() {
        if (!fabrolia$STRUCTURES_LOGGED.compareAndSet(false, true)) {
            return;
        }
        String storageDesc = this.storage instanceof LockedLong2ObjectMap<Optional<R>> locked
                ? "LockedLong2ObjectMap(" + locked.delegate().getClass().getName() + ")"
                : this.storage.getClass().getName();
        boolean ok = this.storage instanceof LockedLong2ObjectMap
                && this.dirtyChunks instanceof ConcurrentLongLinkedOpenHashSet
                && this.pendingLoads instanceof Long2ObjectConcurrentHashMap
                && this.loadedChunks instanceof ConcurrentLongLinkedOpenHashSet;
        if (ok) {
            fabrolia$LOGGER.info("POI storage concurrency structures live: storage={}, dirtyChunks={}, pendingLoads={}, loadedChunks={}",
                    storageDesc, this.dirtyChunks.getClass().getSimpleName(),
                    this.pendingLoads.getClass().getSimpleName(), this.loadedChunks.getClass().getSimpleName());
        } else {
            IllegalStateException failure = new IllegalStateException(
                    "POI storage concurrency structures defeated: storage=" + storageDesc
                            + ", dirtyChunks=" + this.dirtyChunks.getClass().getName()
                            + ", pendingLoads=" + this.pendingLoads.getClass().getName()
                            + ", loadedChunks=" + this.loadedChunks.getClass().getName());
            IslandCommands.publishAndPropagate(failure);
        }
    }
}
