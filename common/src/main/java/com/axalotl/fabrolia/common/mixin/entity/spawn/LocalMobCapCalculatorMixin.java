package com.axalotl.fabrolia.common.mixin.entity.spawn;

import com.axalotl.fabrolia.api.fastutil.Long2ObjectConcurrentHashMap;
import com.axalotl.fabrolia.api.spawn.FabroliaLocalCapView;
import com.axalotl.fabrolia.api.spawn.FabroliaMobCountsView;
import com.axalotl.fabrolia.common.parallelised.utils.LocalCapPackReservation;
import com.axalotl.fabrolia.common.parallelised.utils.LocalCapSeedBridge;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LocalMobCapCalculator;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicIntegerArray;

@Mixin(value = LocalMobCapCalculator.class, priority = 1100)
public abstract class LocalMobCapCalculatorMixin implements FabroliaLocalCapView {

    /** Capture first, then acquire atomically against the arena owner's close. */
    @Unique
    private volatile NativeArena fabrolia$capArena;

    @Override
    public void fabrolia$setCapArena(NativeArena arena) {
        this.fabrolia$capArena = arena;
    }

    /** Set once, before first use, by the island lane that owns this calculator. */
    @Unique
    private boolean fabrolia$serial;

    /** Island lanes run a sequential chunk pass and can use plain maps instead of concurrent ones. */
    @Override
    public void fabrolia$useSerialLane() {
        if (this.fabrolia$capArena != null || !this.playerMobCounts.isEmpty()
                || !this.playersNearChunk.isEmpty()) {
            throw new IllegalStateException(
                    "serial local-cap lane requires a fresh calculator without an arena");
        }
        this.playerMobCounts = new HashMap<>();
        this.playersNearChunk = new Long2ObjectOpenHashMap<>();
        this.fabrolia$serial = true;
    }

    @Override
    public boolean fabrolia$serialLane() {
        return this.fabrolia$serial;
    }

    @Inject(method = "canSpawn", at = @At("HEAD"), cancellable = true)
    private void fabrolia$rustCanSpawn(MobCategory category, ChunkPos pos,
                                       CallbackInfoReturnable<Boolean> cir) {
        NativeArena arena = this.fabrolia$capArena;
        if (arena == null || !arena.tryAcquire()) return;
        Throwable failure = null;
        try {
            int r = arena.canSpawn(category.ordinal(), pos.x(), pos.z());
            if (r < 0) {
                throw new IllegalStateException("native local-cap canSpawn failed");
            }
            cir.setReturnValue(r == 1);
        } catch (Throwable t) {
            failure = t;
            throw t;
        } finally {
            arena.release(failure);
        }
    }

    /**
     * Collapses runs of equal (chunk, category) census entries into one weighted seed step.
     * Keep statics in {@link LocalCapSeedBridge}: adding initialized static fields to this mixin
     * breaks target instance {@code @Unique} initialization.
     */
    @Override
    public void fabrolia$seedJavaShadow(long[] chunks, int[] cats, int n) {
        int i = 0;
        while (i < n) {
            long chunk = chunks[i];
            int cat = cats[i];
            int end = i + 1;
            while (end < n && chunks[end] == chunk && cats[end] == cat) {
                end++;
            }
            this.fabrolia$addMobs(chunk, cat, end - i);
            i = end;
        }
    }

    @Inject(method = "addMob", at = @At("HEAD"), cancellable = true)
    private void fabrolia$rustAddMob(ChunkPos pos, MobCategory category, CallbackInfo ci) {
        if (LocalCapSeedBridge.SEED_BYPASS.get() != null) return;
        NativeArena arena = this.fabrolia$capArena;
        if (arena == null || !arena.tryAcquire()) return;
        Throwable failure = null;
        try {
            arena.addMob(category.ordinal(), pos.x(), pos.z());
            ci.cancel();
        } catch (Throwable t) {
            failure = t;
            throw t;
        } finally {
            arena.release(failure);
        }
    }

    @Shadow
    protected abstract List<ServerPlayer> getPlayersNear(ChunkPos pos);

    /**
     * Count-weighted Java-map seed: runs one real {@code addMob} so any mod overwrite (e.g. VMP)
     * picks the exact same players as approval, then adds the remaining {@code count - 1} copies.
     */
    @Override
    public void fabrolia$addMobs(long packedChunk, int categoryOrdinal, int count) {
        if (count <= 0) {
            return;
        }
        ChunkPos pos = new ChunkPos(ChunkPos.getX(packedChunk), ChunkPos.getZ(packedChunk));
        MobCategory cat = LocalCapSeedBridge.CATS[categoryOrdinal];
        ArrayList<LocalMobCapCalculator.MobCounts> touched = LocalCapSeedBridge.beginSeedRecording();
        try {
            ((LocalMobCapCalculator) (Object) this).addMob(pos, cat);
        } finally {
            LocalCapSeedBridge.endSeedRecording();
        }
        try {
            for (int i = 0, n = touched.size(); i < n; i++) {
                ((FabroliaMobCountsView) (Object) touched.get(i))
                        .fabrolia$addCopies(categoryOrdinal, count - 1);
            }
        } finally {
            touched.clear();
        }
    }

    /**
     * Fused chunk-pass approval and atomic pack reservation ({@link LocalCapPackReservation}).
     * Uses the open native arena if present, otherwise the Java shadow; post-entry arena errors are fatal.
     */
    @Override
    public int fabrolia$tryReservePack(long packedChunk, int categoryOrdinal, int pack) {
        NativeArena arena = this.fabrolia$capArena;
        if (arena != null && arena.tryAcquire()) {
            Throwable failure = null;
            try {
                int r = arena.tryReservePack(categoryOrdinal,
                        ChunkPos.getX(packedChunk), ChunkPos.getZ(packedChunk), pack);
                if (r > 0) {
                    return pack | FABROLIA_NATIVE_RESERVATION;
                }
                if (r == 0) return 0;
                throw new IllegalStateException("native local-cap reservation failed");
            } catch (Throwable t) {
                failure = t;
                throw t;
            } finally {
                arena.release(failure);
            }
        }
        List<ServerPlayer> players = this.getPlayersNear(
                new ChunkPos(ChunkPos.getX(packedChunk), ChunkPos.getZ(packedChunk)));
        int n = players.size();
        if (n == 0) {
            return 0; // vanilla canSpawn: no near player -> false
        }
        AtomicIntegerArray[] scratch = LocalCapSeedBridge.reserveScratch(n);
        for (int i = 0; i < n; i++) {
            LocalMobCapCalculator.MobCounts mc = this.playerMobCounts
                    .computeIfAbsent(players.get(i), k -> new LocalMobCapCalculator.MobCounts());
            scratch[i] = ((FabroliaMobCountsView) (Object) mc).fabrolia$countsArray();
        }
        int cap = LocalCapSeedBridge.CATS[categoryOrdinal].getMaxInstancesPerChunk();
        return LocalCapPackReservation.tryReserve(scratch, n, categoryOrdinal, cap, pack) ? pack : 0;
    }

    @Override
    public void fabrolia$releasePack(long packedChunk, int categoryOrdinal, int token) {
        int pack = token & ~FABROLIA_NATIVE_RESERVATION;
        if (pack <= 0) {
            return;
        }
        if ((token & FABROLIA_NATIVE_RESERVATION) != 0) {
            NativeArena arena = this.fabrolia$capArena;
            // Retired native reservations must never be released into Java counts.
            if (arena == null || !arena.tryAcquire()) return;
            Throwable failure = null;
            try {
                arena.releasePack(categoryOrdinal,
                        ChunkPos.getX(packedChunk), ChunkPos.getZ(packedChunk), pack);
            } catch (Throwable t) {
                failure = t;
                throw t;
            } finally {
                arena.release(failure);
            }
            return;
        }
        List<ServerPlayer> players = this.getPlayersNear(
                new ChunkPos(ChunkPos.getX(packedChunk), ChunkPos.getZ(packedChunk)));
        int n = players.size();
        if (n == 0) {
            return;
        }
        AtomicIntegerArray[] scratch = LocalCapSeedBridge.reserveScratch(n);
        int m = 0;
        for (int i = 0; i < n; i++) {
            LocalMobCapCalculator.MobCounts mc = this.playerMobCounts.get(players.get(i));
            if (mc != null) {
                scratch[m++] = ((FabroliaMobCountsView) (Object) mc).fabrolia$countsArray();
            }
        }
        LocalCapPackReservation.release(scratch, m, categoryOrdinal, pack);
    }

    @Mutable
    @Final
    @Shadow
    private Map<ServerPlayer, LocalMobCapCalculator.MobCounts> playerMobCounts;

    @Mutable
    @Final
    @Shadow
    private Long2ObjectMap<List<ServerPlayer>> playersNearChunk;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void fabrolia$swapToConcurrentMaps(CallbackInfo ci) {
        ConcurrentHashMap<ServerPlayer, LocalMobCapCalculator.MobCounts> concurrentMobCounts = new ConcurrentHashMap<>();
        if (this.playerMobCounts != null && !this.playerMobCounts.isEmpty()) {
            concurrentMobCounts.putAll(this.playerMobCounts);
        }
        this.playerMobCounts = concurrentMobCounts;

        Long2ObjectConcurrentHashMap<List<ServerPlayer>> concurrentPlayersNear = new Long2ObjectConcurrentHashMap<>();
        if (this.playersNearChunk != null && !this.playersNearChunk.isEmpty()) {
            for (Long2ObjectMap.Entry<List<ServerPlayer>> e : this.playersNearChunk.long2ObjectEntrySet()) {
                concurrentPlayersNear.put(e.getLongKey(), e.getValue());
            }
        }
        this.playersNearChunk = concurrentPlayersNear;
    }

}
