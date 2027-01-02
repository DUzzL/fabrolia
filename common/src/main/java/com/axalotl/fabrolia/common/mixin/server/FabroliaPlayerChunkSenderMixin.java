package com.axalotl.fabrolia.common.mixin.server;

import com.axalotl.fabrolia.common.regions.ChunkBatchAckReplay;
import com.axalotl.fabrolia.common.regions.ChunkDelivery;
import com.axalotl.fabrolia.common.regions.ChunkSendBody;
import com.axalotl.fabrolia.common.regions.ChunkSendHooks;
import com.axalotl.fabrolia.common.regions.FabroliaSenderPlayer;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.NetherPortalPlayerAccess;
import com.axalotl.fabrolia.common.regions.VanillaChunkSends;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.PlayerChunkSender;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.lighting.LevelLightEngine;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.BitSet;
import java.util.List;

/**
 * Adapter between {@code PlayerChunkSender} and {@link ChunkDelivery}. Bypasses vanilla's
 * non-concurrent {@code pendingChunks} mirror so one concurrent lifecycle owns selection,
 * pending queries, drops, and publication. Vanilla {@code sendNextChunks}/{@code sendChunk}/
 * {@code dropChunk} bodies still run when loader/mod hooks exist ({@link VanillaChunkSends}),
 * with {@code require = 0} wraps servicing their vanilla calls.
 */
@Mixin(PlayerChunkSender.class)
public abstract class FabroliaPlayerChunkSenderMixin implements FabroliaSenderPlayer {

    /** Vanilla post-first-ack batch window; caps surplus ACKs while still retiring all live obligations. */
    @Unique private static final int FABROLIA_MAX_PENDING_ACKS = 10;

    @Shadow @Final private boolean memoryConnection;
    @Shadow private int unacknowledgedBatches;
    @Shadow private int maxUnacknowledgedBatches;
    @Shadow private float batchQuota;
    @Shadow private float desiredChunksPerTick;

    @Unique private volatile ServerPlayer fabrolia$player;
    @Unique private final NetherPortalPlayerAccess.ChunkSendScope fabrolia$sendScope =
            new NetherPortalPlayerAccess.ChunkSendScope();
    /** ACK mailbox fields, guarded only by this PlayerChunkSender's monitor (primitives only). */
    @Unique private int fabrolia$pendingAckCount;
    @Unique private int fabrolia$latestAckDesiredBits;
    @Unique private boolean fabrolia$ackMailboxClosed;
    /** Main only: active while vanilla's sendNextChunks runs, with this pass's real quota. */
    @Unique private ChunkSendBody fabrolia$sendBody;
    @Unique private float fabrolia$bodyQuota;

    @Override
    public void fabrolia$setPlayer(ServerPlayer player) {
        fabrolia$player = player;
    }

    @Override
    public ServerPlayer fabrolia$player() {
        return fabrolia$player;
    }

    /** External ACK entry (island or Main); keeps monitor section primitive-only to avoid lock edges. */
    @Override
    public synchronized void fabrolia$enqueueChunkBatchAckBits(int desiredChunksPerTickBits) {
        if (fabrolia$ackMailboxClosed) {
            return;
        }
        fabrolia$latestAckDesiredBits = desiredChunksPerTickBits;
        if (fabrolia$pendingAckCount < FABROLIA_MAX_PENDING_ACKS) {
            fabrolia$pendingAckCount++;
        }
    }

    /** Atomically drains mailbox as {@code [count:32 | desiredRawBits:32]} (primitives only). */
    @Unique
    private synchronized long fabrolia$takeChunkBatchAcks() {
        int count = fabrolia$pendingAckCount;
        if (count == 0) {
            return 0L;
        }
        long snapshot = ((long) count << 32) | (fabrolia$latestAckDesiredBits & 0xffff_ffffL);
        fabrolia$pendingAckCount = 0;
        return snapshot;
    }

    @Override
    public synchronized void fabrolia$discardChunkBatchAcks() {
        fabrolia$pendingAckCount = 0;
        fabrolia$ackMailboxClosed = true;
    }

    /**
     * Routes external ACKs into the mailbox; only {@link ChunkBatchAckReplay}'s Main replay
     * permit runs the original (including C2ME's TAIL) and retires one delivery obligation.
     */
    @WrapMethod(method = "onChunkBatchReceivedByClient")
    private void fabrolia$routeChunkBatchAck(float desiredChunksPerTick, Operation<Void> original) {
        PlayerChunkSender sender = (PlayerChunkSender) (Object) this;
        if (ChunkBatchAckReplay.consume(sender)) {
            original.call(desiredChunksPerTick);
            RegionScheduler.runSuccessBodyIfHealthy(() -> ChunkDelivery.onAck(fabrolia$player));
            return;
        }
        fabrolia$enqueueChunkBatchAckBits(Float.floatToRawIntBits(desiredChunksPerTick));
    }

    /**
     * Main-only drain: replaying the latest desired value N times matches replaying all N
     * (only the final value survives, and C2ME's TAIL scales only that value).
     */
    @Unique
    private void fabrolia$replayChunkBatchAcksOnMain(long snapshot) {
        int count = (int) (snapshot >>> 32);
        if (count == 0) {
            return;
        }
        float latestDesired = Float.intBitsToFloat((int) snapshot);
        PlayerChunkSender sender = (PlayerChunkSender) (Object) this;
        // The mailbox is already cleared: a replay is scalar math plus a non-throwing ledger retire, so no ACK is lost.
        for (int i = 0; i < count; i++) {
            RegionScheduler.runSuccessBodyIfHealthy(() -> ChunkBatchAckReplay.replay(sender, latestDesired));
        }
    }

    @Unique
    private void fabrolia$applyCompletedAndReplay(int completed, long ackSnapshot) {
        if (completed > 0) {
            RegionScheduler.commitSuccessIfHealthy(() -> {
                batchQuota -= completed;
                unacknowledgedBatches++;
            });
        }
        fabrolia$replayChunkBatchAcksOnMain(ackSnapshot);
        RegionScheduler.commitSuccessIfHealthy(() -> {
            if (unacknowledgedBatches < maxUnacknowledgedBatches) {
                float cap = Math.max(1.0f, desiredChunksPerTick);
                batchQuota = Math.min(batchQuota + desiredChunksPerTick, cap);
            }
        });
    }

    @Inject(method = "markChunkPendingToSend", at = @At("HEAD"), cancellable = true)
    private void fabrolia$track(LevelChunk chunk, CallbackInfo ci) {
        ServerPlayer p = fabrolia$player;
        if (p == null) {
            throw new IllegalStateException("chunk sender used before listener bound its owning player");
        }
        ChunkDelivery.track(p, chunk);
        ci.cancel();
    }

    /** Reads ChunkDelivery's concurrent map instead of vanilla's Main-only pendingChunks set. */
    @WrapMethod(method = "isPending")
    private boolean fabrolia$isPendingConcurrent(long chunkKey, Operation<Boolean> original) {
        ServerPlayer player = this.fabrolia$player;
        return player != null ? ChunkDelivery.isPending(player, chunkKey) : original.call(chunkKey);
    }

    /** Does not rebind {@code fabrolia$player} so ChunkDelivery can reject drops for a respawned predecessor. */
    @WrapMethod(method = "dropChunk")
    private void fabrolia$untrack(ServerPlayer player, ChunkPos pos, Operation<Void> original) {
        if (ChunkSendHooks.followDrops()) {
            original.call(player, pos);
        } else {
            ChunkDelivery.untrack(player, pos);
        }
    }

    /** In vanilla's dropChunk: a chunk that is still pending needs no Forget. */
    @WrapOperation(method = "dropChunk", require = 0, at = @At(value = "INVOKE",
            target = "Lit/unimi/dsi/fastutil/longs/LongSet;remove(J)Z"))
    private boolean fabrolia$untrackInVanillaDrop(LongSet pendingChunks, long chunkKey, Operation<Boolean> original,
                                                  @Local(argsOnly = true) ServerPlayer player) {
        return !ChunkDelivery.untrackInVanillaDrop(player, chunkKey);
    }

    /** Applies prior EventLoop batch completion and queued ACKs first, then sends the next batch. */
    @WrapMethod(method = "sendNextChunks")
    private void fabrolia$send(ServerPlayer player, Operation<Void> original) {
        if (fabrolia$sendBody != null) {
            original.call(player);
            return;
        }
        RegionScheduler.throwWorkerFailureIfAny();
        // Exclude the whole pass against a Nether transfer whose Respawn is still in the Main outbox.
        if (!fabrolia$sendScope.tryEnter(player)) return;
        try (var ignored = fabrolia$sendScope) {
            fabrolia$player = player;
            long ackSnapshot = fabrolia$takeChunkBatchAcks();
            int completed = ChunkDelivery.applyCompletedChunkBatch(player);
            fabrolia$applyCompletedAndReplay(completed, ackSnapshot);
            ServerLevel level = player.level() instanceof ServerLevel sl ? sl : null;
            if (level == null) {
                return;
            }
            if (unacknowledgedBatches < maxUnacknowledgedBatches && batchQuota >= 1.0f) {
                if (ChunkSendHooks.changeBatches()) {
                    VanillaChunkSends.sendBatch(player, level, batch -> fabrolia$runBody(player, batch));
                } else {
                    // An offered batch is not yet a success; a later pass commits its completion.
                    ChunkDelivery.sendNextChunks(player, level, (int) fabrolia$batchSize());
                }
            }
            // Also while the client has to catch up: these chunks are on their way.
            VanillaChunkSends.follow(player, level, sent -> fabrolia$runFollowing(player, sent));
        }
    }

    @Override
    public void fabrolia$sendOwed(ServerPlayer player) {
        // On its way to another level: the next send slot looks again.
        if (!fabrolia$sendScope.tryEnter(player)) return;
        try (var ignored = fabrolia$sendScope) {
            if (!(player.level() instanceof ServerLevel level)) return;
            if (!ChunkSendHooks.changeBatches()) {
                // Commit any finished batch without refilling the per-tick quota so sendNextChunks can enter.
                long ackSnapshot = fabrolia$takeChunkBatchAcks();
                int completed = ChunkDelivery.applyCompletedChunkBatch(player);
                if (completed > 0) {
                    RegionScheduler.commitSuccessIfHealthy(() -> {
                        batchQuota -= completed;
                        unacknowledgedBatches++;
                    });
                }
                fabrolia$replayChunkBatchAcksOnMain(ackSnapshot);
                if (unacknowledgedBatches < maxUnacknowledgedBatches && batchQuota >= 1.0f) {
                    ChunkDelivery.sendNextChunks(player, level, (int) fabrolia$batchSize());
                }
                VanillaChunkSends.follow(player, level, sent -> fabrolia$runFollowing(player, sent));
            } else if (unacknowledgedBatches < maxUnacknowledgedBatches && batchQuota >= 1.0f) {
                VanillaChunkSends.sendBatch(player, level, batch -> fabrolia$runBody(player, batch));
            }
        }
    }

    @Override
    public ChunkSendBody fabrolia$sendBody() {
        return fabrolia$sendBody;
    }

    /** Vanilla's sendNextChunks with everything the loader and mods have in it. */
    @Unique
    private void fabrolia$runBody(ServerPlayer player, ChunkSendBody body) {
        fabrolia$bodyQuota = batchQuota;
        fabrolia$sendBody = body;
        try {
            ((PlayerChunkSender) (Object) this).sendNextChunks(player);
        } finally {
            fabrolia$sendBody = null;
        }
    }

    /** The body for a chunk whose batch has already gone out and been accounted for. */
    @Unique
    private void fabrolia$runFollowing(ServerPlayer player, ChunkSendBody sent) {
        int unacknowledged = unacknowledgedBatches;
        int maxUnacknowledged = maxUnacknowledgedBatches;
        float quota = batchQuota;
        unacknowledgedBatches = 0;
        maxUnacknowledgedBatches = 1;
        batchQuota = 1.0f;
        try {
            fabrolia$runBody(player, sent);
        } finally {
            unacknowledgedBatches = unacknowledged;
            maxUnacknowledgedBatches = maxUnacknowledged;
            batchQuota = quota;
        }
    }

    /** Of the body that sends {@code connection} a chunk; null also if a mod calls sendChunk by itself. */
    @Unique
    private static ClientboundLevelChunkWithLightPacket fabrolia$sentPacket(ServerGamePacketListenerImpl connection) {
        ChunkSendBody body = ((FabroliaSenderPlayer) connection.chunkSender).fabrolia$sendBody();
        return body == null ? null : body.sentPacket();
    }

    /** In vanilla's body. The pass has had its refill already: the one the body just made is taken back. */
    @ModifyExpressionValue(method = "sendNextChunks", require = 0, at = @At(value = "INVOKE",
            target = "Lit/unimi/dsi/fastutil/longs/LongSet;isEmpty()Z"))
    private boolean fabrolia$askChunkDelivery(boolean nothingPending) {
        batchQuota = fabrolia$bodyQuota;
        return false;
    }

    @WrapOperation(method = "sendNextChunks", require = 0, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/network/PlayerChunkSender;collectChunksToSend("
                    + "Lnet/minecraft/server/level/ChunkMap;Lnet/minecraft/world/level/ChunkPos;)Ljava/util/List;"))
    private List<LevelChunk> fabrolia$chunksOfBody(PlayerChunkSender sender, ChunkMap map, ChunkPos playerPos,
                                                   Operation<List<LevelChunk>> original) {
        return fabrolia$sendBody.chunks(fabrolia$batchSize());
    }

    /** In singleplayer everything that is ready goes out at once, as in vanilla's collectChunksToSend. */
    @Unique
    private float fabrolia$batchSize() {
        return memoryConnection ? Integer.MAX_VALUE : batchQuota;
    }

    @WrapOperation(method = "sendNextChunks", require = 0, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/network/ServerGamePacketListenerImpl;send("
                    + "Lnet/minecraft/network/protocol/Packet;)V"))
    private void fabrolia$sendBatchEdge(ServerGamePacketListenerImpl connection, Packet<?> packet,
                                        Operation<Void> original) {
        if (fabrolia$sendBody.sentPacket() == null) original.call(connection, packet);
    }

    @WrapOperation(method = "sendChunk", require = 0, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/network/ServerGamePacketListenerImpl;send("
                    + "Lnet/minecraft/network/protocol/Packet;)V"))
    private static void fabrolia$sendChunkOfBody(ServerGamePacketListenerImpl connection, Packet<?> packet,
                                                 Operation<Void> original) {
        if (fabrolia$sentPacket(connection) == null) original.call(connection, packet);
    }

    @WrapOperation(method = "sendChunk", require = 0, at = @At(value = "NEW",
            target = "(Lnet/minecraft/world/level/chunk/LevelChunk;Lnet/minecraft/world/level/lighting/LevelLightEngine;"
                    + "Ljava/util/BitSet;Ljava/util/BitSet;)"
                    + "Lnet/minecraft/network/protocol/game/ClientboundLevelChunkWithLightPacket;"))
    private static ClientboundLevelChunkWithLightPacket fabrolia$packetOfBody(
            LevelChunk chunk, LevelLightEngine light, BitSet skyLight, BitSet blockLight,
            Operation<ClientboundLevelChunkWithLightPacket> original,
            @Local(argsOnly = true) ServerGamePacketListenerImpl connection) {
        ClientboundLevelChunkWithLightPacket sent = fabrolia$sentPacket(connection);
        return sent != null ? sent : original.call(chunk, light, skyLight, blockLight);
    }
}
