package com.axalotl.fabrolia.common.regions;

import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.shorts.ShortSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;

import java.util.List;

/**
 * Main can finish a packet before the island's next broadcast slot. Publish only the dirty
 * marks introduced by this packet. Flushing the entire holder can send an unrelated piston's
 * final state before the client finishes pushing. The actor still needs a correction before
 * the sequence ACK even when not in the chunk's viewer list.
 */
public final class MainPacketBlockCorrections {
    private static final ThreadLocal<MainPacketBlockCorrections> CAPTURE = new ThreadLocal<>();
    private final ServerLevel level;
    private final ServerPlayer actor;
    private final ServerGamePacketListenerImpl listener;
    final Long2ObjectLinkedOpenHashMap<Mark> changes = new Long2ObjectLinkedOpenHashMap<>();

    private MainPacketBlockCorrections(ServerPlayer actor, ServerLevel level) {
        this.level = level;
        this.actor = actor;
        this.listener = actor == null ? null : actor.connection;
    }

    public interface Holder {
        boolean fabrolia$takePacketChange(BlockPos pos, ShortSet generation);

        /**
         * Vanilla's own broadcast of the block entity at {@code pos}. NeoForge and Fabric API also send the
         * synced data attachments a mod has changed on the block entity from there.
         */
        void fabrolia$broadcastBlockEntity(List<ServerPlayer> viewers, Level level, BlockPos pos);
    }

    record Mark(ChunkHolder holder, LevelChunk chunk, ShortSet generation) {}

    /** Called under the holder monitor only for a position not already pending. */
    public static void dirty(ChunkHolder holder, LevelChunk chunk, BlockPos pos, ShortSet generation) {
        var journal = CAPTURE.get();
        if (journal != null && chunk.getLevel() == journal.level) {
            journal.changes.put(pos.asLong(), new Mark(holder, chunk, generation));
        }
    }

    public static boolean capturing() {
        return CAPTURE.get() != null;
    }

    /** A demoted holder or a coalesced older change still needs the actor correction. */
    public static void record(ServerLevel level, BlockPos pos) {
        var journal = CAPTURE.get();
        if (journal != null && journal.level == level && pos != null) {
            journal.changes.putIfAbsent(pos.asLong(), null);
        }
    }

    static MainPacketBlockCorrections suspend() {
        var previous = CAPTURE.get();
        if (previous != null) CAPTURE.remove();
        return previous;
    }

    static void restore(MainPacketBlockCorrections previous) {
        if (previous != null) CAPTURE.set(previous);
    }

    static MainPacketBlockCorrections capture(ServerPlayer actor, ServerLevel level, Runnable body) {
        var outer = CAPTURE.get();
        var journal = new MainPacketBlockCorrections(actor, level);
        CAPTURE.set(journal);
        try {
            body.run();
        } finally {
            if (outer == null) CAPTURE.remove();
            else CAPTURE.set(outer);
        }
        if (outer != null && outer.level == level) {
            journal.changes.long2ObjectEntrySet().fastForEach(entry -> {
                if (entry.getValue() == null) outer.changes.putIfAbsent(entry.getLongKey(), null);
                else outer.changes.put(entry.getLongKey(), entry.getValue());
            });
        }
        return journal;
    }

    /** A sign command may briefly own more islands than the enclosing packet. */
    static void beforeRelease(IslandRegistry.PIsland releasing) {
        var journal = CAPTURE.get();
        if (journal == null || journal.changes.isEmpty()) return;
        CAPTURE.remove();
        try {
            RegionScheduler.runSuccessBodyIfHealthy(() -> journal.publish(true, releasing));
        } finally {
            CAPTURE.set(journal);
        }
    }

    public static void run(ServerPlayer actor, ServerLevel level, Runnable body) {
        var journal = capture(actor, level, body);
        if (!journal.changes.isEmpty()) {
            RegionScheduler.runSuccessBodyIfHealthy(() -> journal.publish(false, null));
        }
    }

    /** Never acquire another island during publication. A null releasing owner denotes a global fence. */
    private void publish(boolean beforeRelease, IslandRegistry.PIsland releasing) {
        RegionizedServer runtime = RegionScheduler.forLevel(level);
        for (var it = changes.long2ObjectEntrySet().fastIterator(); it.hasNext();) {
            var entry = it.next();
            BlockPos pos = BlockPos.of(entry.getLongKey());
            long key = ChunkPos.pack(pos);
            var owner = runtime == null ? null : runtime.islandOwnerOfChunk(key);
            if (beforeRelease) {
                if (owner == null) continue;
                if (releasing == null ? IslandCommands.mainHolds(owner) : owner != releasing) continue;
            }
            if (owner != null && !runtime.currentThreadHoldsAllClaims()
                    && !IslandCommands.mainHolds(owner) && !IslandCommands.mainFenceOwns(owner)) continue;
            Mark mark = entry.getValue();
            if (beforeRelease) it.remove();
            boolean notify = mark != null && level.getChunkSource().getVisibleChunkIfPresent(key) == mark.holder
                    && mark.holder.getTickingChunk() == mark.chunk
                    && ((Holder) mark.holder).fabrolia$takePacketChange(pos, mark.generation);
            boolean correctActor = listener != null && actor.connection == listener && listener.player == actor
                    && actor.level() == level;
            if (!notify && !correctActor) continue;
            var state = level.getBlockState(pos);
            var packet = new ClientboundBlockUpdatePacket(pos, state);
            if (notify) {
                // Same viewer filter as ChunkHolder.broadcastChanges, including VMP's pending-chunk gate.
                var viewers = level.getChunkSource().chunkMap.getPlayers(mark.chunk.getPos(), false);
                for (ServerPlayer viewer : viewers) {
                    viewer.connection.send(packet);
                    if (viewer == actor) correctActor = false;
                }
                if (!viewers.isEmpty() && state.hasBlockEntity()) {
                    ((Holder) mark.holder).fabrolia$broadcastBlockEntity(viewers, level, pos);
                }
            }
            if (correctActor) listener.send(packet);
        }
    }

    /** Under the holder monitor. A new section set after a drain is a different generation. */
    public static boolean take(ShortSet[] sections, int section, BlockPos pos, ShortSet expected) {
        if (sections[section] != expected || !expected.remove(SectionPos.sectionRelativePos(pos))) return false;
        if (expected.isEmpty()) sections[section] = null;
        return true;
    }
}
