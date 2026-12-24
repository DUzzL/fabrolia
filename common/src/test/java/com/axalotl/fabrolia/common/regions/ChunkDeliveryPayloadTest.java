package com.axalotl.fabrolia.common.regions;

import io.netty.buffer.Unpooled;
import net.minecraft.SharedConstants;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.entity.BlockEntityTypes;
import net.minecraft.world.level.levelgen.Heightmap;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.BitSet;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChunkDeliveryPayloadTest {
    @BeforeAll
    static void bootstrapMinecraft() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void measuredSizeMatchesVanillaEncodingWithLightHeightmapsAndMixedNbt() {
        var registries = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        var buffer = new RegistryFriendlyByteBuf(Unpooled.buffer(), registries);
        try {
            var tag = new CompoundTag();
            tag.putString("\0\u07ff\ud83c\udf31", "\0\u0800\ud83c\udf31");
            tag.putByteArray("bytes", new byte[129]);
            tag.putIntArray("ints", new int[23]);
            tag.putLongArray("longs", new long[19]);
            var mixed = new ListTag();
            mixed.add(IntTag.valueOf(83));
            mixed.add(StringTag.valueOf("sample"));
            var literalWrapper = new CompoundTag();
            literalWrapper.putString("", "literal wrapper");
            mixed.add(literalWrapper);
            mixed.add(new CompoundTag());
            tag.put("mixed", mixed);

            int sectionBytes = 3073;
            buffer.writeVarInt(1);
            Heightmap.Types.MOTION_BLOCKING.STREAM_CODEC.encode(buffer, Heightmap.Types.MOTION_BLOCKING);
            buffer.writeLongArray(new long[130]);
            buffer.writeByteArray(new byte[sectionBytes]);
            buffer.writeVarInt(2);
            var typeCodec = ByteBufCodecs.registry(Registries.BLOCK_ENTITY_TYPE);
            buffer.writeByte(0x70).writeShort(120);
            typeCodec.encode(buffer, BlockEntityTypes.CHEST);
            ByteBufCodecs.OPTIONAL_COMPOUND_TAG.encode(buffer, Optional.of(tag));
            buffer.writeByte(0x35).writeShort(-42);
            typeCodec.encode(buffer, BlockEntityTypes.FURNACE);
            ByteBufCodecs.OPTIONAL_COMPOUND_TAG.encode(buffer, Optional.empty());
            var chunk = ClientboundLevelChunkPacketData.STREAM_CODEC.decode(buffer);

            var skyMask = new BitSet();
            skyMask.set(1023); // the mask byte count itself takes two VarInt bytes
            var emptyMask = new BitSet();
            emptyMask.set(7);
            var light = new ClientboundLightUpdatePacketData(skyMask, new BitSet(), new BitSet(), emptyMask,
                    List.of(new byte[2048]), List.of());
            var packet = new ClientboundLevelChunkWithLightPacket(-201, 309, chunk, light);
            buffer.clear();
            ClientboundLevelChunkWithLightPacket.STREAM_CODEC.encode(buffer, packet);
            assertEquals(buffer.readableBytes(), ChunkDeliveryPayload.bytes(packet, sectionBytes, registries));
        } finally {
            buffer.release();
        }
    }

    @Test
    void exhaustedBytesLeaveTheOldestWorkAtTheHeadAcrossUnits() {
        long limit = ChunkDelivery.SEAL_BYTES_PER_UNIT;
        var queued = new ArrayDeque<>(List.of(limit / 2, limit / 2, limit + 1, 0L, 7L));
        ChunkDelivery.drainSeals(() -> queued.isEmpty() ? -1 : queued.removeFirst());
        assertEquals(List.of(limit + 1, 0L, 7L), List.copyOf(queued));
        queued.add(15L);
        ChunkDelivery.drainSeals(() -> queued.isEmpty() ? -1 : queued.removeFirst());
        assertEquals(List.of(0L, 7L, 15L), List.copyOf(queued),
                "the oversized oldest seal runs on its own unit instead of starving behind smaller work");
        ChunkDelivery.drainSeals(() -> queued.isEmpty() ? -1 : queued.removeFirst());
        assertTrue(queued.isEmpty());
    }

    @Test
    void backlogGraceRequiresTheExactKeyOnAProgressingCurrentOwnerAndIsBounded() {
        var original = new IslandRegistry.PIsland(1, 0);
        var successor = new IslandRegistry.PIsland(2, 0);
        long key = 171L;
        long now = 10 * ChunkDelivery.REQUESTED_MAX_WAIT_NANOS;
        long age = ChunkDelivery.REQUESTED_TIMEOUT_NANOS + 1;
        original.pendingSnapshotKeys.add(key);
        original.lastSnapshotDrainNanos = now - 1;
        assertFalse(ChunkDelivery.overdueRequest(original, key, now, age));

        successor.lastSnapshotDrainNanos = now - 1;
        assertTrue(ChunkDelivery.overdueRequest(successor, key, now, age),
                "other traffic on the new owner cannot cover an untransferred lease");
        successor.pendingSnapshotKeys.add(key);
        assertFalse(ChunkDelivery.overdueRequest(successor, key, now, age));
        assertTrue(ChunkDelivery.overdueRequest(successor, key, now, ChunkDelivery.REQUESTED_MAX_WAIT_NANOS + 1),
                "requeueing does not renew the original hard deadline");
        assertTrue(ChunkDelivery.overdueRequest(successor, key, now + age, age),
                "an idle mailbox still escalates at the original timeout");
    }

    @Test
    void countBudgetAlsoBoundsUnloadedOrAlreadySealedKeys() {
        var queued = new ArrayDeque<Long>();
        for (int i = 0; i < ChunkDelivery.SEALS_PER_UNIT; i++) queued.add(0L);
        queued.add(9L);
        ChunkDelivery.drainSeals(() -> queued.isEmpty() ? -1 : queued.removeFirst());
        assertEquals(List.of(9L), List.copyOf(queued));
        ChunkDelivery.drainSeals(() -> queued.isEmpty() ? -1 : queued.removeFirst());
        assertTrue(queued.isEmpty());
    }
}
