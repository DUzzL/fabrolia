package com.axalotl.fabrolia.common.mixin.entity;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.regions.FlatEntityTickListAccess;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectMaps;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntityTickList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

import java.util.function.Consumer;
import java.util.List;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.EntityTickListSnapshotAccess;
import com.axalotl.fabrolia.common.regions.TickListMember;

@Mixin(EntityTickList.class)
public class EntityTickListMixin implements EntityTickListSnapshotAccess, FlatEntityTickListAccess {
    @Shadow private Int2ObjectMap<Entity> active;
    @Shadow private Int2ObjectMap<Entity> passive;
    @Shadow private Int2ObjectMap<Entity> iterated;

    /** Bumped by every membership mutation, under this monitor. */
    @Unique
    private long fabrolia$membershipVersion;

    /** The last insertion number handed out (TickListMember), under this monitor. */
    @Unique
    private long fabrolia$lastSeq;

    /** Writers invalidate under the membership lock. A hit reads one fully published
     * insertion-order cut; no reader outside that lock touches the live map. */
    @Unique
    private volatile List<Entity> fabrolia$snapshot;

    @Override
    public List<Entity> fabrolia$snapshotEntities() {
        List<Entity> cached = this.fabrolia$snapshot;
        if (cached != null) return cached;
        synchronized (this) {
            cached = this.fabrolia$snapshot;
            if (cached == null) {
                // The array never escapes its read-only wrapper. List.copyOf would
                // copy the array returned by the fastutil values view a second time.
                Entity[] members = this.active.values().toArray(new Entity[this.active.size()]);
                cached = java.util.Collections.unmodifiableList(java.util.Arrays.asList(members));
                this.fabrolia$snapshot = cached;
            }
            return cached;
        }
    }

    /**
     * Preserve Mojang's exact active/passive linked-map semantics while making the
     * state transition safe. The consumer itself must run outside this monitor: it
     * may legitimately add/remove an entity before returning.
     */
    @Unique
    private void fabrolia$ensureMutableActive() {
        if (this.iterated != this.active) return;
        this.passive.clear();
        for (Int2ObjectMap.Entry<Entity> entry
                : Int2ObjectMaps.fastIterable(this.active)) {
            this.passive.put(entry.getIntKey(), entry.getValue());
        }
        Int2ObjectMap<Entity> previous = this.active;
        this.active = this.passive;
        this.passive = previous;
    }

    @WrapMethod(method = "add")
    private void add(Entity entity, Operation<Void> original) {
        synchronized (this) {
            fabrolia$ensureMutableActive();
            if (fabrolia$putActive(entity) != entity) {
                this.fabrolia$snapshot = null;
            }
        }
        // Region-owned entity index mirrors EntityTickList membership (no-op when the
        // region scheduler is dormant).
        RegionScheduler.onEntityAdd(entity);
    }

    @Unique
    private Entity fabrolia$putActive(Entity entity) {
        Entity previous = this.active.put(entity.getId(), entity);
        this.fabrolia$lastSeq = TickListMember.put(this, this.fabrolia$lastSeq, previous, entity);
        this.fabrolia$membershipVersion++;
        return previous;
    }

    @WrapMethod(method = "remove")
    private void remove(Entity entity, Operation<Void> original) {
        synchronized (this) {
            fabrolia$ensureMutableActive();
            Entity removed = this.active.remove(entity.getId());
            if (removed != null) {
                this.fabrolia$snapshot = null;
                TickListMember.leave(removed, this);
            }
            this.fabrolia$membershipVersion++;
        }
        RegionScheduler.onEntityRemove(entity);
    }

    @WrapMethod(method = "contains")
    private boolean contains(Entity entity, Operation<Boolean> original) {
        synchronized (this) {
            return this.active.containsKey(entity.getId());
        }
    }

    @WrapMethod(method = "ensureActiveIsNotIterated")
    private void ensureActiveIsNotIterated(Operation<Void> original) {
        synchronized (this) {
            fabrolia$ensureMutableActive();
        }
    }

    @WrapMethod(method = "forEach")
    private void forEach(Consumer<Entity> output, Operation<Void> original) {
        fabrolia$visitFlatEntities(output, null);
    }

    @Override
    public final boolean fabrolia$visitFlatEntities(Consumer<Entity> collect, Consumer<Entity> ordered) {
        final Int2ObjectMap<Entity> snapshot;
        synchronized (this) {
            if (this.iterated != null) {
                throw new UnsupportedOperationException("Only one concurrent iteration supported");
            }
            snapshot = this.active;
            this.iterated = snapshot;
        }
        try {
            var members = snapshot.values();
            boolean serial = ordered != null && ParallelProcessor.flatCutRequiresSerialTicks(members);
            Consumer<Entity> visit = serial ? ordered : collect;
            for (Entity entity : members) visit.accept(entity);
            return serial;
        } finally {
            synchronized (this) {
                if (this.iterated != snapshot) {
                    throw new IllegalStateException("EntityTickList iteration identity changed");
                }
                this.iterated = null;
            }
        }
    }
}
