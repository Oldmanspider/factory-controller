package dev.factorycontroller;

import static dev.factorycontroller.FactoryImporter.MAX_NBT_BYTES;
import static dev.factorycontroller.FactoryImporter.MAX_SIDE;
import static dev.factorycontroller.FactoryImporter.MAX_VOLUME;
import static dev.factorycontroller.FactoryImporter.limit;
import static dev.factorycontroller.FactoryImporter.require;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Map;

import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream;
import org.apache.commons.io.input.BoundedInputStream;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.Tag;
import net.minecraft.nbt.TagTypes;

/**
 * One streaming pass, even when blocks precede the size and palette. A normal full cube is 72 MiB on
 * the wire before gzip. Keep only primitive coordinates and indices (16 MiB max), not two million NBT
 * compounds. All variable payloads, including ignored entities and unknown tags, share the old NBT quota.
 */
final class SchematicReader {
    static final int MAX_PALETTE = 65_536, MAX_METADATA_BYTES = 32 << 20;
    private final NbtAccounter metadata = new NbtAccounter(MAX_METADATA_BYTES, 64);
    private final Map<Integer, CompoundTag> data = new HashMap<>();
    private ListTag palette;
    private long[] blocks;

    private SchematicReader() {}

    static SchematicReader read(byte[] compressed) throws IOException {
        var bytes = new ByteArrayInputStream(compressed);
        // Only one Create gzip member. One extra byte distinguishes an exact fit from a truncated stream.
        try (var gzip = new GzipCompressorInputStream(bytes, false);
             var bounded = new BoundedInputStream(gzip, MAX_NBT_BYTES + 1L);
             var in = new DataInputStream(new BufferedInputStream(bounded))) {
            try {
                var result = new SchematicReader();
                result.readRoot(in);
                require(in.read() == -1 && bytes.available() == 0); // CRC/trailer, no trailing bytes or members
                return result;
            } finally {
                limit(gzip.getUncompressedCount() <= MAX_NBT_BYTES);
            }
        }
    }

    int count() { return blocks.length; }
    ListTag palette() { return palette; }
    int state(int i) { return (int) (blocks[i] >>> 32); }
    BlockPos position(int i) {
        int pos = (int) blocks[i];
        return new BlockPos(pos & 127, (pos >>> 7) & 127, pos >>> 14);
    }
    CompoundTag data(int i) {
        var tag = data.get(i);
        require(tag != null); // Only requested for boards and links, both require configuration.
        return tag;
    }

    private void readRoot(DataInputStream in) throws IOException {
        require(in.readUnsignedByte() == Tag.TAG_COMPOUND);
        metadata.pushDepth();
        metadata.accountBytes(48L + 2L * in.readUTF().length());
        BlockPos size = null;
        for (int type; (type = in.readUnsignedByte()) != Tag.TAG_END;) {
            String name = in.readUTF();
            switch (name) {
                case "size" -> {
                    require(size == null);
                    vectorHeader(in, type);
                    int x = in.readInt(), y = in.readInt(), z = in.readInt();
                    require(x > 0 && y > 0 && z > 0);
                    limit(x <= MAX_SIDE && y <= MAX_SIDE && z <= MAX_SIDE && x * y * z <= MAX_VOLUME);
                    size = new BlockPos(x, y, z);
                }
                case "palette" -> {
                    require(palette == null);
                    int count = compoundList(in, type, MAX_PALETTE);
                    metadata.pushDepth();
                    metadata.accountBytes(37L + 4L * count);
                    palette = new ListTag();
                    for (int i = 0; i < count; i++) palette.add(CompoundTag.TYPE.load(in, metadata));
                    metadata.popDepth();
                }
                case "palettes" -> require(false);
                case "blocks" -> {
                    require(blocks == null);
                    blocks = new long[compoundList(in, type, MAX_VOLUME)];
                    metadata.pushDepth();
                    readBlocks(in);
                    metadata.popDepth();
                }
                default -> payload(in, type, name);
            }
        }
        metadata.popDepth();
        require(size != null && palette != null && !palette.isEmpty());
        if (blocks == null) blocks = new long[0]; // Preserve the importer's "empty" result.
        int x = size.getX(), y = size.getY(), z = size.getZ();
        limit(blocks.length <= x * y * z);
        var seen = new BitSet();
        for (int i = 0; i < blocks.length; i++) {
            int pos = (int) blocks[i];
            require((pos & 127) < x && ((pos >>> 7) & 127) < y && (pos >>> 14) < z);
            require(state(i) < palette.size() && !seen.get(pos)); // Also validate filtered cells.
            seen.set(pos);
        }
    }

    private void readBlocks(DataInputStream in) throws IOException {
        for (int i = 0; i < blocks.length; i++) {
            metadata.pushDepth();
            int pos = -1, state = -1;
            boolean hasData = false;
            for (int type; (type = in.readUnsignedByte()) != Tag.TAG_END;) {
                String name = in.readUTF();
                switch (name) {
                    case "pos" -> {
                        require(pos == -1);
                        vectorHeader(in, type);
                        int x = in.readInt(), y = in.readInt(), z = in.readInt();
                        require(x >= 0 && x < MAX_SIDE && y >= 0 && y < MAX_SIDE && z >= 0 && z < MAX_SIDE);
                        pos = x | y << 7 | z << 14;
                    }
                    case "state" -> {
                        require(type == Tag.TAG_INT && state == -1);
                        state = in.readInt();
                        require(state >= 0);
                    }
                    case "nbt" -> {
                        require(!hasData);
                        hasData = true;
                        Tag value = payload(in, type, name);
                        if (value instanceof CompoundTag tag && !tag.isEmpty()) data.put(i, tag);
                    }
                    default -> payload(in, type, name);
                }
            }
            metadata.popDepth();
            require(pos >= 0 && state >= 0);
            blocks[i] = (long) state << 32 | pos;
        }
    }

    private Tag payload(DataInputStream in, int type, String name) throws IOException {
        require(type <= Tag.TAG_LONG_ARRAY);
        metadata.accountBytes(28L + 2L * name.length() + 36L);
        return TagTypes.getType(type).load(in, metadata);
    }

    private static int compoundList(DataInputStream in, int type, int maximum) throws IOException {
        require(type == Tag.TAG_LIST);
        int element = in.readUnsignedByte(), count = in.readInt();
        require(count >= 0 && (element == Tag.TAG_COMPOUND || count == 0 && element == Tag.TAG_END));
        limit(count <= maximum);
        return count;
    }

    private static void vectorHeader(DataInputStream in, int type) throws IOException {
        require(type == Tag.TAG_LIST && in.readUnsignedByte() == Tag.TAG_INT && in.readInt() == 3);
    }
}
