package com.axalotl.fabrolia.common.mixin.world;

import com.axalotl.fabrolia.common.parallelised.utils.FabroliaNeighborUpdaterState;
import com.axalotl.fabrolia.common.parallelised.utils.FabroliaThreadNeighborUpdaters;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.redstone.CollectingNeighborUpdater;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import java.lang.ref.WeakReference;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

/** See {@link FabroliaThreadNeighborUpdaters}. */
@Mixin(Level.class)
public abstract class LevelThreadNeighborUpdaterMixin implements FabroliaThreadNeighborUpdaters {

    @Shadow @Final
    protected CollectingNeighborUpdater neighborUpdater;

    @Shadow @Final
    private Thread thread;

    /** Instance of the level's construction thread (Main for server levels); only that thread touches it. */
    @Unique
    private CollectingNeighborUpdater fabrolia$ownerThreadUpdater;

    @Unique
    private final ThreadLocal<Slot> fabrolia$otherThreadSlots = new ThreadLocal<>();

    /** Weak references let retired pool workers' slots and updaters be collected before level unload. */
    @Unique
    private final Queue<WeakReference<Slot>> fabrolia$allOtherThreadSlots = new ConcurrentLinkedQueue<>();

    @Unique
    private volatile boolean fabrolia$threadUpdatersReleased;

    @Override
    public CollectingNeighborUpdater fabrolia$threadNeighborUpdater() {
        if (Thread.currentThread() == this.thread) {
            CollectingNeighborUpdater own = this.fabrolia$ownerThreadUpdater;
            if (own == null) {
                own = fabrolia$newThreadUpdater();
                this.fabrolia$ownerThreadUpdater = own;
            }
            return own;
        }
        Slot slot = this.fabrolia$otherThreadSlots.get();
        if (slot == null) {
            slot = new Slot();
            this.fabrolia$otherThreadSlots.set(slot);
            this.fabrolia$allOtherThreadSlots.removeIf(ref -> ref.refersTo(null));
            this.fabrolia$allOtherThreadSlots.add(new WeakReference<>(slot));
        }
        CollectingNeighborUpdater updater = slot.updater;
        if (updater == null) {
            updater = fabrolia$newThreadUpdater();
            // After unload, never re-attach an updater (and the level) to a worker.
            if (!this.fabrolia$threadUpdatersReleased) slot.updater = updater;
        }
        return updater;
    }

    @Override
    public void fabrolia$releaseThreadNeighborUpdaters() {
        // Detach the level from worker ThreadLocal slots; the slots themselves clear when threads expunge them.
        this.fabrolia$threadUpdatersReleased = true;
        for (WeakReference<Slot> ref : this.fabrolia$allOtherThreadSlots) {
            Slot slot = ref.get();
            if (slot != null) slot.updater = null;
        }
    }

    @Unique
    private CollectingNeighborUpdater fabrolia$newThreadUpdater() {
        CollectingNeighborUpdater primary = this.neighborUpdater;
        if (primary.getClass() != CollectingNeighborUpdater.class) {
            throw new IllegalStateException("Fabrolia runs one vanilla CollectingNeighborUpdater per thread;"
                    + " cannot replicate subclass " + primary.getClass().getName());
        }
        CollectingNeighborUpdater updater = new CollectingNeighborUpdater((Level) (Object) this,
                ((FabroliaNeighborUpdaterState) primary).fabrolia$maxChainedNeighborUpdates());
        ((FabroliaNeighborUpdaterState) updater).fabrolia$followDebugListenerOf(primary);
        return updater;
    }

    @ModifyExpressionValue(method = "neighborShapeChanged",
            at = @At(value = "FIELD",
                    target = "Lnet/minecraft/world/level/Level;neighborUpdater:"
                            + "Lnet/minecraft/world/level/redstone/CollectingNeighborUpdater;",
                    opcode = Opcodes.GETFIELD),
            require = 1,
            allow = 1)
    private CollectingNeighborUpdater fabrolia$shapeUpdateOnThreadUpdater(CollectingNeighborUpdater primary) {
        return fabrolia$threadNeighborUpdater();
    }
}
