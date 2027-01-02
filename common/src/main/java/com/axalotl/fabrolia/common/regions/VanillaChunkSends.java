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
 * Runs vanilla's {@code PlayerChunkSender.sendNextChunks} on Main for mod hooks ({@link ChunkSendHooks}):
 * {@link #follow} invokes post-send hooks once a {@link ChunkDelivery} batch is queued; {@link #sendBatch}
 * lets vanilla build and send batches when a mod intercepts chunk packets (e.g., Polymer).
 * Holds the player's and chunks' islands non-blockingly and defers busy islands via {@link Owed}.
 */
public final class VanillaChunkSends {

    private static final long FENCE_AFTER_NANOS = 1_000_000_000L;

    private VanillaChunkSends() {}

    record SentChunk(Rec record, LevelChunk chunk, ClientboundLevelChunkWithLightPacket sentPacket,
                     ServerPlayer recipient) implements ChunkSendBody {
        @Override
        public List<LevelChunk> chunks(float batchQuota) {
            return List.of(chunk);
        }

        private boolean owedTo(PlayerState session, ServerPlayer player, ServerLevel level) {
            return recipient == player && chunk.getLevel() == level
                    && session.records.get(record.chunkKey) == record;
        }
    }

    public static void follow(ServerPlayer player, ServerLevel level, Consumer<ChunkSendBody> vanillaBody) {
        PlayerState session = ChunkDelivery.session(player);
        if (session == null || session.pendingChunkSent.isEmpty()) return;
        pass(session, player, level, islands -> {
            List<SentChunk> owed = new ArrayList<>(session.pendingChunkSent);
            session.pendingChunkSent.clear();
            for (SentChunk sent : owed) {
                if (session.closed || !sent.owedTo(session, player, level)) continue;
                if (!islands.hold(sent.record.chunkKey)) {
                    session.pendingChunkSent.add(sent);
                } else if (!session.closed && sent.owedTo(session, player, level)) {
                    // A ready mark on the chunk's island can replace its record before we claim it.
                    vanillaBody.accept(sent);
                }
            }
        });
    }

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
            if (record.st != ChunkDelivery.St.TRACKED) continue;
            // Vanilla limits pending keys before asking whether their chunks are ready.
            chosen++;
            LevelChunk chunk = level.getChunkSource().chunkMap.getChunkToSend(record.chunkKey);
            if (chunk != null && islands.hold(record.chunkKey) && record.beginVanillaSend()) {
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

    /**
     * Brings Main back once {@code chunkKey}'s island yields, without ever escalating to an
     * all-island fence (a redstone clock chunk must not stop other islands).
     */
    static void comeBackWhenIdle(PlayerState session, ServerLevel level, long chunkKey) {
        if (session.owed != null) return;
        Owed owed = new Owed(session, level, chunkKey, System.nanoTime());
        session.owed = owed;
        RegionScheduler.publishMainTracking(level.getServer(), owed);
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
                if (session.owed == null) session.owedSinceNanos = 0L;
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

        /**
         * The player's chunk if its island is in a tick; null if the player is between owners (the next send looks
         * again).
         */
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
