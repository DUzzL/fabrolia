package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.PlayerChunkSender;

/**
 * One-shot thread-local authority for replaying a compacted chunk-batch ACK on physical Main.
 * Every external ACK enters the mailbox; only {@link #replay} arms the vanilla body, and
 * {@link #consume} clears the permit before the body runs so re-entrant ACKs enqueue behind it
 * while {@link #ACTIVE} rejects nested internal replays.
 */
public final class ChunkBatchAckReplay {

    private static final ThreadLocal<PlayerChunkSender> PERMIT = new ThreadLocal<>();
    private static final ThreadLocal<PlayerChunkSender> ACTIVE = new ThreadLocal<>();

    private ChunkBatchAckReplay() { }

    /** Main-only internal entry used by PlayerChunkSender's mailbox drain. */
    public static void replay(PlayerChunkSender sender, float desiredChunksPerTick) {
        if (sender == null) {
            throw new IllegalArgumentException("null chunk sender replay");
        }
        ServerPlayer player = ((FabroliaSenderPlayer) (Object) sender).fabrolia$player();
        MinecraftServer server = player == null ? null : player.level().getServer();
        if (!RegionalPlayerEntityTicksV2.isPhysicalServerThread(server)) {
            throw new IllegalStateException("chunk-batch ACK replay requires physical Main");
        }
        if (ACTIVE.get() != null || PERMIT.get() != null) {
            throw new IllegalStateException("nested chunk-batch ACK replay");
        }
        ACTIVE.set(sender);
        PERMIT.set(sender);
        try {
            sender.onChunkBatchReceivedByClient(desiredChunksPerTick);
            if (PERMIT.get() == sender) {
                throw new IllegalStateException("chunk-batch ACK replay permit was not consumed");
            }
        } finally {
            PERMIT.remove();
            ACTIVE.remove();
        }
    }

    /**
     * Called by the PlayerChunkSender wrapper. Successful consumption is the
     * sole authority to invoke its transformed original body and ledger ACK.
     */
    public static boolean consume(PlayerChunkSender sender) {
        if (sender == null || PERMIT.get() != sender) {
            return false;
        }
        PERMIT.remove();
        return true;
    }
}
