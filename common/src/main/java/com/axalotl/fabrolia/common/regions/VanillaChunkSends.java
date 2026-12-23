package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.regions.ChunkDelivery.PlayerState;
import com.axalotl.fabrolia.common.regions.ChunkDelivery.Rec;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.chunk.LevelChunk;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * Runs vanilla's own {@code PlayerChunkSender.sendNextChunks} for the code that the loader and other
 * mods have in it ({@link ChunkSendHooks}). {@link ChunkDelivery} sends chunks without that method: an
 * island seals the packet and the connection's event loop writes the batch. What a mod sends together
 * with a chunk (synced attachments, components, NeoForge's {@code ChunkWatchEvent.Sent}) would stay
 * on the server.
 *
 * <ul>
 * <li>Code that follows a chunk runs for each chunk once its batch is in the connection's queue, with
 * vanilla's packets left out ({@link #follow}). Its data arrives behind the batch instead of between
 * the chunks, and later if the chunk's island is in the middle of a tick.</li>
 * <li>If a mod changes the batch itself (Polymer translates blocks for each client), vanilla's body
 * builds and sends it ({@link #sendBatch}).</li>
 * </ul>
 *
 * <p>All of it runs on Main, as in vanilla, while Main holds the player's island and the chunk's. Main
 * never waits for a running island: what is left over is taken up when that island ends its tick
 * ({@link Owed}).
 */
public final class VanillaChunkSends {

    /** A chunk whose islands never pause together gets a fence of all islands after this time. */
    private static final long FENCE_AFTER_NANOS = 1_000_000_000L;

    private VanillaChunkSends() {
    }

    /** A chunk on its way to {@code recipient}: what follows it is still owed. */
    record SentChunk(Rec record, LevelChunk chunk, ClientboundLevelChunkWithLightPacket sentPacket,
                     ServerPlayer recipient) implements ChunkSendBody {
        @Override
        public List<LevelChunk> chunks(float batchQuota) {
            return List.of(chunk);
        }

        /** A respawn, a new level, a drop or a newer send of the chunk ends the debt. */
        private boolean owedTo(PlayerState session, ServerPlayer player, ServerLevel level) {
            return recipient == player && chunk.getLevel() == level
                    && session.records.get(record.chunkKey) == record;
        }
    }

    /** Runs {@code vanillaBody} for each sent chunk that is still owed to the player, in the order of the sends. */
    public static void follow(ServerPlayer player, ServerLevel level, Consumer<ChunkSendBody> vanillaBody) {
        PlayerState session = ChunkDelivery.session(player);
        if (session == null || session.pendingChunkSent.isEmpty()) return;
        pass(session, player, level, islands -> {
            List<SentChunk> owed = new ArrayList<>(session.pendingChunkSent);
            session.pendingChunkSent.clear();
            for (SentChunk sent : owed) {
                if (session.closed || !sent.owedTo(session, player, level)) continue;
                if (islands.hold(sent.record.chunkKey)) {
                    vanillaBody.accept(sent);
                } else {
                    session.pendingChunkSent.add(sent);
                }
            }
        });
    }

    /** Lets {@code vanillaBody} send the player's next batch. */
    public static void sendBatch(ServerPlayer player, ServerLevel level, Consumer<ChunkSendBody> vanillaBody) {
        PlayerState session = ChunkDelivery.session(player);
        if (session == null || session.closed || !session.hasUnsent()) return;
        pass(session, player, level, islands -> vanillaBody.accept(quota ->
                nextBatch(session, player, level, islands, (int) quota)));
    }

    private static List<LevelChunk> nextBatch(PlayerState session, ServerPlayer player, ServerLevel level,
                                              Islands islands, int size) {
        List<LevelChunk> chunks = new ArrayList<>();
        List<Rec> records = new ArrayList<>();
        int chosen = 0;
        for (Rec record : session.candidates.prepare(player.chunkPosition().pack())) {
            if (chosen == size) break;
            LevelChunk chunk = record.st != ChunkDelivery.St.TRACKED ? null
                    : level.getChunkSource().chunkMap.getChunkToSend(record.chunkKey);
            if (chunk == null) continue;
            // A chunk that has to wait keeps its place: farther ones must not use up the batch.
            chosen++;
            if (islands.hold(record.chunkKey) && record.beginVanillaSend()) {
                chunks.add(chunk);
                records.add(record);
            }
        }
        if (!records.isEmpty()) session.vanillaSends(records.toArray(Rec[]::new));
        return chunks;
    }

    /** One pass of Main over a player's chunks, with the player's island and the chunks' islands. */
    private static void pass(PlayerState session, ServerPlayer player, ServerLevel level, Consumer<Islands> body) {
        // Code in the pass that makes Main wait can come back here.
        if (session.inVanillaSend) return;
        Islands islands = new Islands(level);
        session.inVanillaSend = true;
        boolean ran;
        try {
            // Holds the player too: a chunk that its island drops meanwhile must not get more data.
            ran = AsyncIslandPlayerTicks.tryRunMainTrackingView(player, () -> islands.with(body));
        } finally {
            session.inVanillaSend = false;
        }
        Long waitsFor = ran ? islands.waitsFor : islands.runsPlayer(player);
        if (waitsFor != null) {
            comeBack(session, level, waitsFor);
        } else if (ran) {
            session.owedSinceNanos = 0L;
        }
    }

    private static void comeBack(PlayerState session, ServerLevel level, long chunkKey) {
        long now = System.nanoTime();
        if (session.owedSinceNanos == 0L) session.owedSinceNanos = now;
        if (session.owed != null) return;
        Owed owed = new Owed(session, level, chunkKey, now);
        session.owed = owed;
        if (now - session.owedSinceNanos < FENCE_AFTER_NANOS) {
            RegionScheduler.publishMainTracking(level.getServer(), owed);
        } else {
            RegionScheduler.enqueueMainOnlyLater(
                    () -> AsyncIslandPlayerTicks.runFencedMainMutation("chunk sending code of mods", owed));
        }
    }

    /** Brings Main back to a player's chunks as soon as it gets the island it found running. */
    private record Owed(PlayerState session, ServerLevel level, long chunkKey, long publishedNanos)
            implements RegionScheduler.MainTrackingPublication {
        @Override
        public IslandRegistry.PIsland claimOwner() {
            RegionizedServer runtime = RegionScheduler.forLevel(level);
            return runtime == null ? null : runtime.islandOwnerOfChunk(chunkKey);
        }

        @Override
        public void run() {
            session.owed = null;
            ServerPlayer player = session.player;
            if (!session.closed && player.level() == level) {
                ((FabroliaSenderPlayer) player.connection.chunkSender).fabrolia$sendOwed(player);
            } else {
                // The chunks of the next level have not waited yet.
                session.owedSinceNanos = 0L;
            }
        }

        @Override
        public void cancelUnrun() {
            session.owed = null;
        }
    }

    /** The islands of the chunks of one pass. */
    private static final class Islands {
        private final RegionizedServer runtime;
        private final List<IslandRegistry.PIsland> taken = new ArrayList<>(2);
        /** Asked once per pass, so that what is owed for one chunk keeps its order. */
        private final List<IslandRegistry.PIsland> running = new ArrayList<>(2);
        private Long waitsFor;

        private Islands(ServerLevel level) {
            runtime = RegionScheduler.forLevel(level);
        }

        private boolean hold(long chunkKey) {
            IslandRegistry.PIsland owner = runtime == null || !runtime.asyncActive
                    ? null : runtime.islandOwnerOfChunk(chunkKey);
            if (owner == null || IslandCommands.mainHolds(owner) || IslandCommands.fenceWindowHeld()) return true;
            if (!running.contains(owner)) {
                if (IslandCommands.tryMainClaim(owner, "chunk sending code of mods")) {
                    taken.add(owner);
                    return true;
                }
                running.add(owner);
            }
            if (waitsFor == null) waitsFor = chunkKey;
            return false;
        }

        /** The player's chunk if its island is in a tick; null if the player is between owners (the next send looks again). */
        private Long runsPlayer(ServerPlayer player) {
            long chunkKey = player.chunkPosition().pack();
            IslandRegistry.PIsland owner = runtime == null ? null : runtime.islandOwnerOfChunk(chunkKey);
            return owner != null && !IslandCommands.mainHolds(owner) && owner.unitClaim.get() ? chunkKey : null;
        }

        private void with(Consumer<Islands> body) {
            Throwable failure = null;
            try {
                body.accept(this);
            } catch (Throwable thrown) {
                failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
            }
            for (IslandRegistry.PIsland island : taken.reversed()) {
                try {
                    IslandCommands.mainRelease(island);
                } catch (Throwable cleanup) {
                    failure = RegionScheduler.publishFatalAndSelectWinner(FailStops.mergeFailure(failure, cleanup));
                }
            }
            if (failure != null) FailStops.<RuntimeException>rethrow(failure);
        }
    }
}
