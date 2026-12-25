package com.axalotl.fabrolia.common.mixin.world;

import com.axalotl.fabrolia.common.regions.AcceptedTickAccess;
import com.axalotl.fabrolia.common.regions.CausalScheduledTickIndex;
import com.axalotl.fabrolia.common.regions.FabroliaTickDomain;
import com.axalotl.fabrolia.common.regions.ScheduledTickIslandAdmission;
import com.axalotl.fabrolia.common.regions.TickDomains;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.SavedTick;
import net.minecraft.world.ticks.ScheduledTick;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Group;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * Clock-domain tag storage ({@link FabroliaTickDomain}) and container-API guards on {@link LevelChunkTicks}.
 * Only the public container API is touched because Lithium replaces vanilla's internal queue/dedup fields.
 * {@code getAll} and {@code pack} mutate (compacting on Lithium, lazily for {@code getAll}), so they run under
 * the container monitor; {@code poll} stays unwrapped on the hot path and relies on {@code SyncAllMixin}.
 */
@Mixin(value = LevelChunkTicks.class, priority = 2000)
public abstract class LevelChunkTicksMixin implements FabroliaTickDomain,
        CausalScheduledTickIndex, AcceptedTickAccess<Object> {

    @Unique
    private boolean fabrolia$restoringAccepted;

    @Override
    public void fabrolia$restoreAccepted(ScheduledTick<Object> tick) {
        synchronized (this) {
            fabrolia$restoringAccepted = true;
            try {
                ((LevelChunkTicks<Object>) (Object) this).schedule(tick);
            } finally {
                fabrolia$restoringAccepted = false;
            }
        }
    }

    // Consume the one-call bypass before queue insertion invokes onTickAdded so reentrant schedules still dedup.
    @Group(name = "fabrolia$acceptedAdmission", min = 1, max = 1)
    @WrapOperation(method = "schedule", at = @At(value = "INVOKE",
            target = "Ljava/util/Set;add(Ljava/lang/Object;)Z"), require = 0)
    private boolean fabrolia$restoreVanillaAdmission(Set<Object> set, Object tick, Operation<Boolean> original) {
        boolean restore = fabrolia$restoringAccepted;
        fabrolia$restoringAccepted = false;
        return original.call(set, tick) | restore;
    }

    @Group(name = "fabrolia$acceptedAdmission", min = 1, max = 1)
    @WrapOperation(method = "schedule", at = @At(value = "INVOKE",
            target = "Lit/unimi/dsi/fastutil/ints/IntOpenHashSet;add(I)Z", remap = false), require = 0)
    private boolean fabrolia$restoreLithiumAdmission(IntOpenHashSet set, int tick, Operation<Boolean> original) {
        boolean restore = fabrolia$restoringAccepted;
        fabrolia$restoringAccepted = false;
        return original.call(set, tick) | restore;
    }

    /** Monotonic by design; see {@link CausalScheduledTickIndex}. */
    @Unique
    private volatile boolean fabrolia$mayContainPulseSensitiveTick;

    @Inject(method = "<init>(Ljava/util/List;)V", at = @At("RETURN"))
    private void fabrolia$indexPackedPulseTicks(List<SavedTick<?>> pendingTicks, CallbackInfo ci) {
        for (SavedTick<?> tick : pendingTicks) {
            if (ScheduledTickIslandAdmission.requiresPulseCoherence(tick.type())) {
                fabrolia$markPulseSensitiveTick();
                return;
            }
        }
    }

    @Override
    public boolean fabrolia$mayContainPulseSensitiveTick() {
        return fabrolia$mayContainPulseSensitiveTick;
    }

    @Override
    public void fabrolia$markPulseSensitiveTick() {
        fabrolia$mayContainPulseSensitiveTick = true;
    }

    @Unique
    private boolean fabrolia$holdUsedUp;

    @Override
    public boolean fabrolia$holdUsedUp() {
        return fabrolia$holdUsedUp;
    }

    @Override
    public void fabrolia$setHoldUsedUp(boolean usedUp) {
        fabrolia$holdUsedUp = usedUp;
    }

    /** Snapshots {@code getAll()} inside the container monitor because Lithium compacts lazily on iteration. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    @WrapMethod(method = "getAll")
    private Stream<ScheduledTick<?>> fabrolia$snapshotGetAll(Operation<Stream<ScheduledTick<?>>> original) {
        fabrolia$assertBlanketSyncOnce();
        Supplier supplier = original::call;
        return TickDomains.snapshotAll((LevelChunkTicks) (Object) this, supplier);
    }

    /**
     * Runs {@code pack()} inside the container monitor because Lithium compacts eagerly and chunk saves run off-thread.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    @WrapMethod(method = "pack")
    private List<SavedTick<?>> fabrolia$packUnderMonitor(long currentTick, Operation<List<SavedTick<?>>> original) {
        fabrolia$assertBlanketSyncOnce();
        Supplier supplier = () -> original.call(currentTick);
        return TickDomains.packUnderMonitor((LevelChunkTicks) (Object) this, supplier);
    }

    @Unique
    private static final AtomicBoolean fabrolia$BLANKET_CHECKED = new AtomicBoolean();

    @Unique
    private static final List<String> fabrolia$BLANKET_METHODS =
            List.of("schedule", "peek", "poll", "removeIf", "hasScheduledTick", "unpack");

    @Unique
    private static final Logger fabrolia$LOGGER = LoggerFactory.getLogger("Fabrolia/TickContainer");

    /** One-shot cold-path check that {@code SyncAllMixin} still synchronizes the remaining container API. */
    @Unique
    private static void fabrolia$assertBlanketSyncOnce() {
        if (fabrolia$BLANKET_CHECKED.get() || !fabrolia$BLANKET_CHECKED.compareAndSet(false, true)) {
            return;
        }
        List<String> unguarded = new ArrayList<>();
        for (String name : fabrolia$BLANKET_METHODS) {
            boolean found = false;
            boolean allSynchronized = true;
            for (Method m : LevelChunkTicks.class.getDeclaredMethods()) {
                int mod = m.getModifiers();
                if (!m.getName().equals(name) || Modifier.isStatic(mod) || m.isSynthetic() || m.isBridge()) {
                    continue;
                }
                found = true;
                allSynchronized &= Modifier.isSynchronized(mod);
            }
            if (!found || !allSynchronized) {
                unguarded.add(name);
            }
        }
        if (!unguarded.isEmpty()) {
            fabrolia$LOGGER.error("LevelChunkTicks container API is NO LONGER blanket-synchronized for {} — "
                    + "the SyncAllMixin entry was removed or a method renamed without replacing the "
                    + "per-container monitor. These methods are now unguarded against concurrent drains, which "
                    + "re-arms Lithium's cached-head hazards (audit §4.4 silent chunk death, §4.5 bucket "
                    + "destruction, §4.6 compaction under a drainer). Restore the entry or wrap the remaining API.",
                    unguarded);
        } else {
            fabrolia$LOGGER.info("LevelChunkTicks container monitor in force on {}", fabrolia$BLANKET_METHODS);
        }
    }

    @Unique private volatile long fabrolia$domainIsland = FabroliaTickDomain.WALL;
    @Unique private volatile long fabrolia$domainGen = -1;

    @Override
    public long fabrolia$domainIsland() {
        return fabrolia$domainIsland;
    }

    @Override
    public long fabrolia$domainGen() {
        return fabrolia$domainGen;
    }

    @Override
    public void fabrolia$setDomain(long islandId, long gen) {
        this.fabrolia$domainIsland = islandId;
        this.fabrolia$domainGen = gen;
    }
}
