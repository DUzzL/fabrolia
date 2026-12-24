package com.axalotl.fabrolia.common.regions;

import net.minecraft.core.BlockPos;
import net.minecraft.core.IdMap;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.*;
import net.minecraft.network.VarInt;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData;
import net.minecraft.world.level.block.entity.BlockEntityType;

import java.util.BitSet;
import java.util.List;

/** Size of a 26.4 chunk packet body before protocol framing or compression. */
final class ChunkDeliveryPayload {
    private ChunkDeliveryPayload() {}

    static long bytes(ClientboundLevelChunkWithLightPacket packet, int sectionBytes, RegistryAccess registries) {
        ClientboundLevelChunkPacketData chunk = packet.chunkData();
        ClientboundLightUpdatePacketData light = packet.lightData();
        long bytes = 2L * Integer.BYTES + arrayBytes(sectionBytes);
        var heightmaps = chunk.getHeightmaps();
        bytes += VarInt.getByteSize(heightmaps.size());
        for (long[] values : heightmaps.values()) {
            // Every Heightmap.Types codec ID fits one VarInt byte.
            bytes += 1L + VarInt.getByteSize(values.length) + (long) values.length * Long.BYTES;
        }
        var entities = new BlockEntityBytes(registries);
        chunk.forEachBlockEntityTag(packet.x(), packet.z(), entities);
        bytes += VarInt.getByteSize(entities.count) + entities.bytes;
        return bytes + maskBytes(light.skyYMask()) + maskBytes(light.blockYMask())
                + maskBytes(light.emptySkyYMask()) + maskBytes(light.emptyBlockYMask())
                + lightBytes(light.skyUpdates()) + lightBytes(light.blockUpdates());
    }

    private static long arrayBytes(int length) {
        return (long) VarInt.getByteSize(length) + length;
    }

    private static long maskBytes(BitSet mask) {
        return arrayBytes((int) ((mask.length() + 7L) / 8));
    }

    private static long lightBytes(List<byte[]> sections) {
        long bytes = VarInt.getByteSize(sections.size());
        for (int i = 0, size = sections.size(); i < size; i++) {
            bytes += arrayBytes(sections.get(i).length);
        }
        return bytes;
    }

    private static final class BlockEntityBytes implements ClientboundLevelChunkPacketData.BlockEntityTagOutput {
        private final RegistryAccess registries;
        private IdMap<BlockEntityType<?>> ids;
        private int count;
        private long bytes;

        BlockEntityBytes(RegistryAccess registries) {
            this.registries = registries;
        }

        @Override
        public void accept(BlockPos pos, BlockEntityType<?> type, CompoundTag tag) {
            if (ids == null) ids = registries.idMapOrThrow(Registries.BLOCK_ENTITY_TYPE);
            count++;
            // Packed X/Z, Y, type ID, and an unnamed NBT tag (or its END marker).
            bytes += 1L + Short.BYTES + VarInt.getByteSize(ids.getId(type))
                    + 1 + (tag == null ? 0 : tagBytes(tag));
        }
    }

    private static long tagBytes(Tag tag) {
        return switch (tag) {
            case EndTag ignored -> 0;
            case ByteTag ignored -> 1;
            case ShortTag ignored -> Short.BYTES;
            case IntTag ignored -> Integer.BYTES;
            case LongTag ignored -> Long.BYTES;
            case FloatTag ignored -> Float.BYTES;
            case DoubleTag ignored -> Double.BYTES;
            case ByteArrayTag array -> Integer.BYTES + (long) array.size();
            case IntArrayTag array -> Integer.BYTES + (long) array.size() * Integer.BYTES;
            case LongArrayTag array -> Integer.BYTES + (long) array.size() * Long.BYTES;
            case StringTag string -> utfBytes(string.value());
            case CompoundTag compound -> compoundBytes(compound);
            case ListTag list -> listBytes(list);
            default -> tag.sizeInBytes(); // A mod-defined tag does not have a vanilla wire layout.
        };
    }

    private static long compoundBytes(CompoundTag compound) {
        long bytes = 1; // END
        for (var entry : compound.entrySet()) {
            Tag tag = entry.getValue();
            bytes++; // member tag ID
            if (tag.getId() != Tag.TAG_END) bytes += utfBytes(entry.getKey()) + tagBytes(tag);
        }
        return bytes;
    }

    private static long listBytes(ListTag list) {
        long bytes = 1L + Integer.BYTES;
        int rawType = Tag.TAG_END;
        long wrappedElements = 0;
        for (int i = 0, size = list.size(); i < size; i++) {
            Tag element = list.get(i);
            int type = element.getId();
            if (rawType == Tag.TAG_END) rawType = type;
            else if (type != rawType) rawType = Tag.TAG_COMPOUND;
            // ListTag writes mixed lists as compounds, escaping a literal wrapper too.
            if (!(element instanceof CompoundTag compound) || compound.size() == 1 && compound.contains("")) {
                wrappedElements += type == Tag.TAG_END ? 1 : 4;
            }
            bytes += tagBytes(element);
        }
        return rawType == Tag.TAG_COMPOUND ? bytes + wrappedElements : bytes;
    }

    /** DataOutput.writeUTF uses modified UTF-8, including for NUL and surrogate code units. */
    private static long utfBytes(String value) {
        long bytes = Short.BYTES;
        for (int i = 0, length = value.length(); i < length; i++) {
            char c = value.charAt(i);
            bytes += c >= 1 && c <= 127 ? 1 : c <= 2047 ? 2 : 3;
        }
        return bytes;
    }
}
