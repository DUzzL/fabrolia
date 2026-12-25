package com.axalotl.fabrolia.common.mixin.world;

import com.axalotl.fabrolia.common.regions.TicketLockBind;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.Ticket;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.TicketStorage;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

import java.util.List;

/**
 * Runs every public entry point that touches the ticket maps under the owning ChunkMap's monitor, bound when
 * {@code ServerChunkCache} is built ({@link TicketLockBind}). Workers write tickets through
 * {@code DistanceManager.addPlayer/removePlayer} and already hold that monitor, while Main's own work (purge, pearl
 * renewals, forced chunks) would run without a lock: a rehash could lose a ticket. Lock order: ChunkMap before any
 * ticket state; purge and consolidation are bounded and never park under it. Not tied to regions being on, because
 * worker tickets are possible without them.
 */
@Mixin(TicketStorage.class)
public abstract class TicketStorageSyncMixin implements TicketLockBind {

    @Unique
    private volatile Object fabrolia$ticketLock;

    @Override
    public void fabrolia$setTicketLock(Object lock) {
        this.fabrolia$ticketLock = lock;
    }

    @WrapMethod(method = "addTicketWithRadius")
    private void fabrolia$syncAddRadius(TicketType type, ChunkPos pos, int radius,
                                        Operation<Void> original) {
        Object lock = this.fabrolia$ticketLock;
        if (lock == null) {
            original.call(type, pos, radius);
            return;
        }
        synchronized (lock) {
            original.call(type, pos, radius);
        }
    }

    @WrapMethod(method = "addTicket(Lnet/minecraft/server/level/Ticket;Lnet/minecraft/world/level/ChunkPos;)V")
    private void fabrolia$syncAdd(Ticket ticket, ChunkPos pos, Operation<Void> original) {
        Object lock = this.fabrolia$ticketLock;
        if (lock == null) {
            original.call(ticket, pos);
            return;
        }
        synchronized (lock) {
            original.call(ticket, pos);
        }
    }

    @WrapMethod(method = "addTicket(JLnet/minecraft/server/level/Ticket;)Z")
    private boolean fabrolia$syncAddKeyed(long key, Ticket ticket, Operation<Boolean> original) {
        Object lock = this.fabrolia$ticketLock;
        if (lock == null) {
            return original.call(key, ticket);
        }
        synchronized (lock) {
            return original.call(key, ticket);
        }
    }

    @WrapMethod(method = "removeTicketWithRadius")
    private void fabrolia$syncRemoveRadius(TicketType type, ChunkPos pos, int radius,
                                           Operation<Void> original) {
        Object lock = this.fabrolia$ticketLock;
        if (lock == null) {
            original.call(type, pos, radius);
            return;
        }
        synchronized (lock) {
            original.call(type, pos, radius);
        }
    }

    @WrapMethod(method = "removeTicket(Lnet/minecraft/server/level/Ticket;Lnet/minecraft/world/level/ChunkPos;)V")
    private void fabrolia$syncRemove(Ticket ticket, ChunkPos pos, Operation<Void> original) {
        Object lock = this.fabrolia$ticketLock;
        if (lock == null) {
            original.call(ticket, pos);
            return;
        }
        synchronized (lock) {
            original.call(ticket, pos);
        }
    }

    @WrapMethod(method = "removeTicket(JLnet/minecraft/server/level/Ticket;)Z")
    private boolean fabrolia$syncRemoveKeyed(long key, Ticket ticket, Operation<Boolean> original) {
        Object lock = this.fabrolia$ticketLock;
        if (lock == null) {
            return original.call(key, ticket);
        }
        synchronized (lock) {
            return original.call(key, ticket);
        }
    }

    @WrapMethod(method = "removeTicketIf")
    private void fabrolia$syncRemoveIf(TicketStorage.TicketPredicate predicate,
                                       @Nullable Long2ObjectOpenHashMap<List<Ticket>> removed,
                                       Operation<Void> original) {
        Object lock = this.fabrolia$ticketLock;
        if (lock == null) {
            original.call(predicate, removed);
            return;
        }
        synchronized (lock) {
            original.call(predicate, removed);
        }
    }

    @WrapMethod(method = "purgeStaleTickets")
    private void fabrolia$syncPurge(ChunkMap chunkMap, Operation<Void> original) {
        Object lock = this.fabrolia$ticketLock;
        if (lock == null) {
            original.call(chunkMap);
            return;
        }
        synchronized (lock) {
            original.call(chunkMap);
        }
    }

    @WrapMethod(method = "replaceTicketLevelOfType")
    private void fabrolia$syncReplaceLevel(int newLevel, TicketType type, Operation<Void> original) {
        Object lock = this.fabrolia$ticketLock;
        if (lock == null) {
            original.call(newLevel, type);
            return;
        }
        synchronized (lock) {
            original.call(newLevel, type);
        }
    }

    @WrapMethod(method = "updateChunkForced")
    private boolean fabrolia$syncUpdateForced(ChunkPos pos, boolean forced,
                                              Operation<Boolean> original) {
        Object lock = this.fabrolia$ticketLock;
        if (lock == null) {
            return original.call(pos, forced);
        }
        synchronized (lock) {
            return original.call(pos, forced);
        }
    }

    @WrapMethod(method = "activateAllDeactivatedTickets")
    private void fabrolia$syncActivateAll(Operation<Void> original) {
        Object lock = this.fabrolia$ticketLock;
        if (lock == null) {
            original.call();
            return;
        }
        synchronized (lock) {
            original.call();
        }
    }

    @WrapMethod(method = "deactivateTicketsOnClosing")
    private void fabrolia$syncDeactivate(Operation<Void> original) {
        Object lock = this.fabrolia$ticketLock;
        if (lock == null) {
            original.call();
            return;
        }
        synchronized (lock) {
            original.call();
        }
    }

    @WrapMethod(method = "getTickets")
    private List<Ticket> fabrolia$syncGetTickets(long key, Operation<List<Ticket>> original) {
        Object lock = this.fabrolia$ticketLock;
        if (lock == null) {
            return original.call(key);
        }
        synchronized (lock) {
            return original.call(key);
        }
    }

    @WrapMethod(method = "getTicketLevelAt(JZ)I")
    private int fabrolia$syncGetLevelAt(long key, boolean simulation, Operation<Integer> original) {
        Object lock = this.fabrolia$ticketLock;
        if (lock == null) {
            return original.call(key, simulation);
        }
        synchronized (lock) {
            return original.call(key, simulation);
        }
    }

    @WrapMethod(method = "getTicketDebugString")
    private String fabrolia$syncDebugString(long key, boolean simulation,
                                            Operation<String> original) {
        Object lock = this.fabrolia$ticketLock;
        if (lock == null) {
            return original.call(key, simulation);
        }
        synchronized (lock) {
            return original.call(key, simulation);
        }
    }

    @WrapMethod(method = "hasTickets")
    private boolean fabrolia$syncHasTickets(Operation<Boolean> original) {
        Object lock = this.fabrolia$ticketLock;
        if (lock == null) {
            return original.call();
        }
        synchronized (lock) {
            return original.call();
        }
    }

    @WrapMethod(method = "shouldKeepDimensionActive")
    private boolean fabrolia$syncKeepActive(Operation<Boolean> original) {
        Object lock = this.fabrolia$ticketLock;
        if (lock == null) {
            return original.call();
        }
        synchronized (lock) {
            return original.call();
        }
    }

    @WrapMethod(method = "getForceLoadedChunks")
    private LongSet fabrolia$syncForcedChunks(Operation<LongSet> original) {
        Object lock = this.fabrolia$ticketLock;
        if (lock == null) {
            return original.call();
        }
        synchronized (lock) {
            return original.call();
        }
    }

    /** The autosave reads both maps on Main while workers write. */
    @WrapMethod(method = "packTickets")
    private List<com.mojang.datafixers.util.Pair<ChunkPos, Ticket>> fabrolia$syncPack(
            Operation<List<com.mojang.datafixers.util.Pair<ChunkPos, Ticket>>> original) {
        Object lock = this.fabrolia$ticketLock;
        if (lock == null) {
            return original.call();
        }
        synchronized (lock) {
            return original.call();
        }
    }
}
