package dev.factorycontroller;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import dev.factorycontroller.FactorySnapshot.Update;
import io.netty.buffer.Unpooled;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import static dev.factorycontroller.SnapshotCodec.integer;
import static dev.factorycontroller.SnapshotCodec.number;

/** Each ordered transfer starts with the device manifest, followed by changed terrain
 * sections. Only the last part commits the new baseline. Nothing here references a production BE. */
final class PreviewStream {
    static final int PART = 64 * 1024 - 96, BUDGET = 256 * 1024, TIMEOUT_MS = 10_000;
    private static final int MAX_MANIFEST = (SnapshotCodec.MAX_BYTES + PART - 1) / PART;
    private static final int MAX_CHANGES = 2 * SectionCells.MAX_SECTIONS;
    private static void check(boolean valid) {
        if (!valid) throw new IllegalArgumentException("Invalid preview transfer");
    }

    record Part(int menu, int view, long revision, long id, long parent, int index, int manifest,
                int count, byte[] bytes) implements CustomPacketPayload {
        static final Type<Part> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath(FactoryController.MOD_ID, "section"));
        static final StreamCodec<RegistryFriendlyByteBuf, Part> CODEC = StreamCodec.ofMember(Part::write, Part::new);
        Part {
            check(menu >= 0 && view > 0 && revision >= 0 && id > 0 && parent >= 0 && parent < id
                    && index >= 0 && index < count && manifest > 0 && manifest <= MAX_MANIFEST
                    && count >= manifest && count - manifest <= MAX_CHANGES && bytes.length > 0 && bytes.length <= PART
                    && (index >= manifest - 1 || bytes.length == PART));
        }
        private Part(RegistryFriendlyByteBuf buf) {
            this(integer(buf), integer(buf), number(buf, Long.MAX_VALUE), number(buf, Long.MAX_VALUE),
                    number(buf, Long.MAX_VALUE), integer(buf), integer(buf), integer(buf), payload(buf));
        }
        private static byte[] payload(RegistryFriendlyByteBuf buf) {
            int length = (int) number(buf, PART);
            check(length > 0 && length == buf.readableBytes());
            byte[] data = new byte[length];
            buf.readBytes(data);
            return data;
        }
        private void write(RegistryFriendlyByteBuf buf) {
            buf.writeVarInt(menu).writeVarInt(view).writeVarLong(revision).writeVarLong(id).writeVarLong(parent);
            buf.writeVarInt(index).writeVarInt(manifest).writeVarInt(count).writeByteArray(bytes);
        }
        @Override public Type<Part> type() { return TYPE; }
    }

    // Run length + state ID (zero means air). A checkerboard of five-byte IDs also fits a single part.
    static byte[] section(BlockPos base, BlockState[] states) {
        var buf = new FriendlyByteBuf(Unpooled.buffer(256, PART));
        try {
            buf.writeBlockPos(base);
            if (states != null) {
                check(states.length == SectionCells.VOLUME);
                for (int i = 0; i < states.length;) {
                    var state = states[i];
                    int next = i + 1;
                    while (next < states.length && states[next] == state) next++;
                    int id = state == null ? 0 : Block.getId(state) + 1;
                    check(state == null || id > 0 && Block.stateById(id - 1) == state && !state.isAir()
                            && !SectionCells.device(state) && !state.is(Blocks.STRUCTURE_VOID));
                    buf.writeVarInt(next - i).writeVarInt(id);
                    i = next;
                }
            }
            byte[] copy = new byte[buf.readableBytes()];
            buf.readBytes(copy);
            return copy;
        } finally { buf.release(); }
    }

    static final class Budget {
        private long tick = Long.MIN_VALUE;
        private int remaining, parts;
        boolean available(long now) {
            if (tick != now) { tick = now; remaining = BUDGET; parts = 12; }
            return remaining >= 65536 && parts > 0;
        }
        void spend(Part part) { remaining -= part.bytes.length + 96; parts--; }
    }

    static final class Sender {
        private final Update update;
        private final long parent;
        private final byte[][] chunks;
        private final int manifest;
        private final List<BlockPos> changed = new ArrayList<>();
        private final Map<BlockPos, BlockState[]> next;
        private int index;

        Sender(Update update, RegistryAccess registry, long parent, Map<BlockPos, BlockState[]> previous,
               Map<BlockPos, BlockState[]> terrain) {
            this.update = update;
            this.parent = parent;
            check(parent >= 0 && parent < update.sequence() && (parent != 0 || previous.isEmpty() && update.full()));
            var buf = new RegistryFriendlyByteBuf(Unpooled.buffer(1024, SnapshotCodec.MAX_BYTES), registry);
            try {
                Update.CODEC.encode(buf, update);
                manifest = (buf.readableBytes() + PART - 1) / PART;
                chunks = new byte[manifest][];
                for (int i = 0; i < manifest; i++) {
                    chunks[i] = new byte[Math.min(PART, buf.readableBytes())];
                    buf.readBytes(chunks[i]);
                }
            } finally { buf.release(); }
            next = update.full() ? Map.copyOf(terrain) : previous;
            check(next.size() <= SectionCells.MAX_SECTIONS);
            if (update.full()) {
                for (var base : previous.keySet()) if (!next.containsKey(base)) changed.add(base);
                next.forEach((base, states) -> {
                    if (!Arrays.equals(previous.get(base), states)) changed.add(base);
                });
            }
        }
        long revision() { return update.revision(); }
        long id() { return update.sequence(); }
        int count() { return manifest + changed.size(); }
        Map<BlockPos, BlockState[]> terrain() { return next; }
        boolean send(long now, Budget budget, Consumer<Part> sink) {
            // Bound both message count and bytes: even a packet compressed to 12 bytes expands to 4096 states.
            while (index < count() && budget.available(now)) {
                byte[] data;
                if (index < manifest) data = chunks[index];
                else {
                    var base = changed.get(index - manifest);
                    data = section(base, next.get(base));
                }
                var part = new Part(update.menuId(), update.viewId(), revision(), id(), parent, index, manifest, count(), data);
                budget.spend(part);
                sink.accept(part);
                if (index < manifest) chunks[index] = null; // The packet, not the terrain queue, owns it now.
                index++;
            }
            return index == count();
        }
    }

    record Result(FactorySnapshot snapshot, long revision, long sequence, boolean full, boolean ack) {}

    private static final class Pending {
        private final Part start;
        // Part owns a heap array. Keep the arrays, not live network buffers, until the manifest
        // arrives; abandoned transfers require no explicit release or contiguous allocation.
        private byte[][] chunks;
        private final Map<BlockPos, SectionCells.Terrain> terrain;
        private final Set<BlockPos> received = new HashSet<>();
        private int index;
        private long progress;
        private Update update;
        private FactorySnapshot devices;
        private SectionCells partial;
        private int shown = -1;

        Pending(Part start, SectionCells base) {
            this.start = start;
            chunks = new byte[start.manifest][];
            Map<BlockPos, SectionCells.Terrain> previous = base == null ? Map.of() : base.terrain();
            // Device-only updates have no section parts and cannot mutate this map.
            terrain = start.count == start.manifest ? previous : new HashMap<>(previous);
        }
        private void section(byte[] data) {
            var buf = new FriendlyByteBuf(Unpooled.wrappedBuffer(data));
            try {
                BlockPos pos = buf.readBlockPos();
                check(pos.equals(SectionCells.origin(pos)) && received.add(pos));
                if (!buf.isReadable()) { check(terrain.remove(pos) != null); return; }
                check(terrain.size() < SectionCells.MAX_SECTIONS || terrain.containsKey(pos));
                var states = new BlockState[SectionCells.VOLUME];
                for (int i = 0; i < states.length;) {
                    int n = (int) number(buf, states.length - i), id = integer(buf);
                    check(n > 0);
                    if (id > 0) {
                        BlockState state = Block.stateById(id - 1);
                        check(Block.getId(state) == id - 1 && !state.isAir() && !SectionCells.device(state)
                                && !state.is(Blocks.STRUCTURE_VOID));
                        Arrays.fill(states, i, i + n, state);
                    }
                    i += n;
                }
                check(!buf.isReadable());
                terrain.put(pos, new SectionCells.Terrain(pos, states));
            } finally { buf.release(); }
        }
        void append(Part p, RegistryAccess registry, FactorySnapshot before, long revision, long now) {
            check(p.index == index && p.id == start.id && p.menu == start.menu && p.view == start.view
                    && p.revision == start.revision && p.parent == start.parent && p.count == start.count && p.manifest == start.manifest);
            if (index < p.manifest) {
                check(index * PART + p.bytes.length <= SnapshotCodec.MAX_BYTES);
                chunks[index] = p.bytes;
                if (index == p.manifest - 1) {
                    // Avoid Netty's default 16-component consolidation for a large device graph.
                    var buf = new RegistryFriendlyByteBuf(Unpooled.wrappedBuffer(MAX_MANIFEST, chunks), registry);
                    try {
                        update = Update.CODEC.decode(buf);
                        check(!buf.isReadable() && update.sequence() == p.id && update.revision() == p.revision
                                && update.menuId() == p.menu && update.viewId() == p.view);
                    } finally { chunks = null; buf.release(); }
                    check(update.full() || p.revision == revision && p.count == p.manifest && before != null);
                    devices = update.merge(before);
                    check(devices != null);
                    for (var cell : devices.cells()) check(SectionCells.device(cell.state()));
                }
            } else section(p.bytes);
            index++;
            progress = now;
        }
        FactorySnapshot snapshot(SectionCells old) {
            // Reuse the entire immutable spatial index for counter-only changes, not just its pages.
            var sections = old != null && terrain == old.terrain() && devices.cells().equals(old.devices())
                    ? old : new SectionCells(terrain, devices.cells(), partial == null ? old : partial);
            partial = sections;
            shown = index;
            return new FactorySnapshot(devices.gameTime(), devices.running(), sections, devices.gauges(), devices.materials());
        }
    }

    static final class Receiver {
        private long sequence, revision = -1;
        private FactorySnapshot devices;
        private SectionCells sections;
        private Pending pending;
        void clear() { sequence = 0; revision = -1; pending = null; devices = null; sections = null; }
        void abandon() { pending = null; }
        boolean waiting() { return pending != null; }
        boolean expired(long now) { return pending != null && now - pending.progress >= TIMEOUT_MS; }
        int percent() { return pending == null ? 0 : 100 * pending.index / pending.start.count; }
        FactorySnapshot partial() {
            // Never expose a hybrid of two revisions. Only a brand new view can display unfinished terrain.
            if (sections != null || pending == null || pending.devices == null || pending.shown == pending.index) return null;
            return pending.snapshot(null);
        }
        Result accept(Part p, RegistryAccess registry, long now) {
            if (p.id <= sequence || p.revision < revision || pending != null
                    && (p.id < pending.start.id || p.revision < pending.start.revision)) return null;
            check(!expired(now));
            if (p.index == 0) {
                check(p.parent == sequence && (pending == null || pending.start.id < p.id));
                pending = new Pending(p, sections);
            }
            check(pending != null);
            pending.append(p, registry, devices, revision, now);
            if (pending.index != p.count) return null;
            FactorySnapshot next = pending.snapshot(sections);
            devices = pending.devices;
            sections = (SectionCells)next.cells();
            revision = p.revision;
            sequence = p.id;
            var result = new Result(next, revision, sequence, pending.update.full(), pending.update.gaugeAck());
            pending = null;
            return result;
        }
    }
}
