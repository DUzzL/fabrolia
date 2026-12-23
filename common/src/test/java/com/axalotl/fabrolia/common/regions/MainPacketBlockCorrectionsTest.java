package com.axalotl.fabrolia.common.regions;

import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.shorts.ShortOpenHashSet;
import it.unimi.dsi.fastutil.shorts.ShortSet;
import net.minecraft.core.SectionPos;
import net.minecraft.core.BlockPos;
import net.minecraft.SharedConstants;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.set;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.unsafe;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A packet body Main runs under an island's claim reports exactly the blocks it changed, so its
 * actor can be corrected before the ACK without publishing the island's other pending holders.
 */
class MainPacketBlockCorrectionsTest {

    private static final BlockPos A = new BlockPos(27, 89, 26);
    private static final BlockPos B = new BlockPos(30, 89, 23);
    private static final BlockPos C = new BlockPos(-5, 64, 300);

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static List<Long> ordered(LongSet set) {
        List<Long> out = new ArrayList<>();
        set.forEach((long value) -> out.add(value));
        return out;
    }

    private static LongSet capture(Runnable body) {
        return MainPacketBlockCorrections.capture(null, null, body).changes.keySet();
    }

    private static void record(BlockPos pos) {
        MainPacketBlockCorrections.record(null, pos);
    }

    @Test
    void drainingAPacketDoesNotConsumeAPistonOrAReplacementGeneration() {
        short piston = SectionPos.sectionRelativePos(A);
        short packet = SectionPos.sectionRelativePos(B);
        ShortSet initial = new ShortOpenHashSet(new short[]{piston, packet});
        ShortSet[] sections = {initial, new ShortOpenHashSet(new short[]{packet})};
        assertTrue(MainPacketBlockCorrections.take(sections, 0, B, initial));
        assertEquals(1, initial.size());
        assertTrue(initial.contains(piston));
        assertFalse(MainPacketBlockCorrections.take(sections, 0, B, initial));
        assertTrue(sections[1].contains(packet));
        ShortSet next = new ShortOpenHashSet(new short[]{packet});
        sections[0] = next;
        assertFalse(MainPacketBlockCorrections.take(sections, 0, B, initial));
        assertTrue(MainPacketBlockCorrections.take(sections, 0, B, next));
        assertNull(sections[0]);
    }

    @Test
    void aRoutedCommandPumpedByMainDoesNotBelongToTheActingPlayer() {
        LongSet changed = capture(() -> {
            record(A);
            var actor = MainPacketBlockCorrections.suspend();
            try {
                record(B);
            } finally {
                MainPacketBlockCorrections.restore(actor);
            }
            record(C);
        });
        assertEquals(List.of(A.asLong(), C.asLong()), ordered(changed));
    }

    @Test
    void aBodyReportsEachChangedBlockOnceInChangeOrder() {
        LongSet changed = capture(() -> {
            record(B);
            record(A);
            record(B);
        });

        assertEquals(List.of(B.asLong(), A.asLong()), ordered(changed));
    }

    @Test
    void changesOutsideABodyAreNotCollected() {
        record(A); // an island unit, a tick phase: not a Main packet body

        LongSet changed = capture(() -> {});

        assertTrue(changed.isEmpty());
        record(C);
        assertTrue(capture(() -> {}).isEmpty(),
                "a finished body leaves no capture behind on the thread");
    }

    @Test
    void aNestedBodyAlsoReportsToTheEnclosingOne() {
        List<Long> inner = new ArrayList<>();
        LongSet outer = capture(() -> {
            record(A);
            inner.addAll(ordered(capture(() -> record(B))));
            record(C);
        });

        assertEquals(List.of(B.asLong()), inner);
        assertEquals(List.of(A.asLong(), B.asLong(), C.asLong()), ordered(outer));
    }

    /** Vanilla's broadcast also carries what a loader hangs on a block entity (synced attachments). */
    @Test
    void viewersGetTheBlockEntityThroughTheHoldersOwnBroadcast() throws Exception {
        var level = (TestLevel) unsafe().allocateInstance(TestLevel.class);
        var source = unsafe().allocateInstance(ServerChunkCache.class);
        var map = (TestChunkMap) unsafe().allocateInstance(TestChunkMap.class);
        var holder = (TestHolder) unsafe().allocateInstance(TestHolder.class);
        var viewer = (ServerPlayer) unsafe().allocateInstance(ServerPlayer.class);
        var listener = (TestListener) unsafe().allocateInstance(TestListener.class);
        viewer.connection = listener;
        List<String> sent = new ArrayList<>();
        listener.sent = sent;
        holder.sent = sent;
        holder.ticking = (LevelChunk) unsafe().allocateInstance(LevelChunk.class);
        set(ChunkAccess.class, holder.ticking, "chunkPos", ChunkPos.containing(A));
        set(LevelChunk.class, holder.ticking, "level", level);
        map.holder = holder;
        map.viewers = List.of(viewer);
        set(ServerChunkCache.class, source, "chunkMap", map);
        level.source = (ServerChunkCache) source;

        MainPacketBlockCorrections.run(null, level,
                () -> MainPacketBlockCorrections.dirty(holder, holder.ticking, A, new ShortOpenHashSet()));

        assertEquals(List.of("block update", "block entity at " + A + " to 1 viewer"), sent);
    }

    private static final class TestLevel extends ServerLevel {
        ServerChunkCache source;
        private TestLevel() { super(null, null, null, null, null, null, null, false); }
        @Override public ServerChunkCache getChunkSource() { return source; }
        @Override public BlockState getBlockState(BlockPos pos) { return Blocks.CHEST.defaultBlockState(); }
        @Override public BlockEntity getBlockEntity(BlockPos pos) { throw new AssertionError("the holder reads it"); }
    }

    private static final class TestChunkMap extends ChunkMap {
        ChunkHolder holder;
        List<ServerPlayer> viewers;
        private TestChunkMap() { super(null, null, null, null, null, null, null, null, null, null, 0, false); }
        @Override protected ChunkHolder getVisibleChunkIfPresent(long key) { return holder; }
        @Override public List<ServerPlayer> getPlayers(ChunkPos pos, boolean borderOnly) { return viewers; }
    }

    private static final class TestHolder extends ChunkHolder implements MainPacketBlockCorrections.Holder {
        LevelChunk ticking;
        List<String> sent;
        private TestHolder() { super(null, 0, null, null, null, null); }
        @Override public LevelChunk getTickingChunk() { return ticking; }
        @Override public boolean fabrolia$takePacketChange(BlockPos pos, ShortSet generation) { return true; }
        @Override public void fabrolia$broadcastBlockEntity(List<ServerPlayer> viewers, Level level, BlockPos pos) {
            sent.add("block entity at " + pos + " to " + viewers.size() + " viewer");
        }
    }

    private static final class TestListener extends ServerGamePacketListenerImpl {
        List<String> sent;
        private TestListener() { super(null, null, null, null); }
        @Override public void send(Packet<?> packet) {
            sent.add(packet instanceof ClientboundBlockUpdatePacket ? "block update" : packet.toString());
        }
    }

    @Test
    void aFailedBodyEndsItsCapture() {
        assertThrows(IllegalStateException.class, () -> capture(() -> {
            record(A);
            throw new IllegalStateException("body failed");
        }));

        record(B);
        assertTrue(capture(() -> {}).isEmpty());
    }
}
