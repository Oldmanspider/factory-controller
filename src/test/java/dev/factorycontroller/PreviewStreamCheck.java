package dev.factorycontroller;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import dev.factorycontroller.FactorySnapshot.Cell;
import dev.factorycontroller.FactorySnapshot.Update;
import dev.factorycontroller.PreviewStream.Budget;
import dev.factorycontroller.PreviewStream.Part;
import dev.factorycontroller.PreviewStream.Receiver;
import dev.factorycontroller.PreviewStream.Sender;
import io.netty.buffer.Unpooled;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.items.ItemStackHandler;

/** Uses the actual wire codecs and time budgets. No client, network or player save is opened. */
final class PreviewStreamCheck {
    private static void rejects(Runnable r) {
        try { r.run(); throw new AssertionError("Accepted broken transfer"); }
        catch (IllegalArgumentException | IndexOutOfBoundsException expected) {}
    }

    private static Part wire(Part part, RegistryAccess registries) {
        var buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), registries);
        try {
            Part.CODEC.encode(buf, part);
            assert buf.readableBytes() < 65536;
            var copy = Part.CODEC.decode(buf);
            assert copy.index() == part.index() && !buf.isReadable() && Arrays.equals(part.bytes(), copy.bytes());
            return copy;
        } finally { buf.release(); }
    }

    private static void rejectWire(RegistryAccess registry, byte... bytes) {
        var buf = new RegistryFriendlyByteBuf(Unpooled.wrappedBuffer(bytes), registry);
        try { rejects(() -> Part.CODEC.decode(buf)); }
        finally { buf.release(); }
    }

    private static void protocolEdges(RegistryAccess registry, Part start, Part section, FactorySnapshot empty) {
        // Menu, view, revision, sequence, parent, index, manifest, count, length, data.
        byte[] valid = {1, 2, 4, 1, 0, 0, 1, 1, 1, 42};
        var trailing = Arrays.copyOf(valid, valid.length + 1);
        rejectWire(registry, trailing);
        rejectWire(registry, Arrays.copyOf(valid, valid.length - 1));
        // Redundant continuation groups used to decode to the same menu or payload length.
        rejectWire(registry, new byte[]{(byte) 0x81, 0, 2, 4, 1, 0, 0, 1, 1, 1, 42});
        rejectWire(registry, new byte[]{1, 2, 4, 1, 0, 0, 1, 1, (byte) 0x81, 0, 42});
        var max = new Part(Integer.MAX_VALUE, Integer.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE,
                Long.MAX_VALUE - 1, 0, 1, 1, new byte[PreviewStream.PART]);
        var decoded = wire(max, registry);
        assert decoded.menu() == max.menu() && decoded.view() == max.view() && decoded.revision() == max.revision()
                && decoded.id() == max.id() && decoded.parent() == max.parent();

        var pending = new Receiver();
        assert pending.accept(start, registry, 0) == null;
        var stale = new Sender(new Update(1, 2, true, empty, 3, 2), registry, 0, Map.of(), Map.of());
        var parts = new ArrayList<Part>();
        assert stale.send(0, new Budget(), parts::add);
        assert pending.accept(parts.getFirst(), registry, 100) == null && pending.waiting();
        assert pending.expired(PreviewStream.TIMEOUT_MS); // A stale first part cannot reset the progress timer.
        assert pending.accept(section, registry, 101) == null && pending.partial().cells().size() == SectionCells.VOLUME;

        // Make an otherwise valid single-run page spell 4096 as 80 a0 00 instead of 80 20.
        var raw = section.bytes();
        assert raw[8] == (byte) 0x80 && raw[9] == 0x20;
        var bad = Arrays.copyOf(raw, raw.length + 1);
        System.arraycopy(raw, 10, bad, 11, raw.length - 10);
        bad[9] = (byte) 0xa0;
        bad[10] = 0;
        pending.clear();
        pending.accept(start, registry, 0);
        rejects(() -> pending.accept(new Part(1, 2, 4, 1, 0, 1, 1, start.count(), bad), registry, 1));
        rejects(() -> new Sender(new Update(1, 2, true, empty, 4, 2), registry, 2, Map.of(), Map.of()));
    }

    static void run(RegistryAccess registries, BlockState gauge, BlockState link, Item schematic) {
        limits(registries, gauge, link, schematic);
        var stone = Blocks.STONE.defaultBlockState();
        var dirt = Blocks.DIRT.defaultBlockState();
        var dense = new BlockState[4096];
        Arrays.fill(dense, stone);
        var terrain = new HashMap<BlockPos,BlockState[]>();
        for (int x = -64; x < 64; x += 16) for (int y = -64; y < 64; y += 16)
            for (int z = -64; z < 64; z += 16) terrain.put(new BlockPos(x,y,z), dense);
        var first = FactorySnapshot.capture(null, true);
        var sender = new Sender(new Update(1, 2, true, first, 4, 1), registries, 0, Map.of(), terrain);
        var receiver = new Receiver();
        var budget = new Budget();
        var packets = new ArrayList<Part>();
        long tick = 0;
        boolean done;
        do {
            var sent = new ArrayList<Part>();
            done = sender.send(tick, budget, sent::add);
            assert !sent.isEmpty() && sent.size() <= 12;
            assert sent.stream().mapToInt(p -> p.bytes().length + 96).sum() <= PreviewStream.BUDGET;
            if (!done) assert !sender.send(tick, budget, p -> { throw new AssertionError("Reused allowance"); });
            packets.addAll(sent);
            tick++;
        } while (!done);
        assert tick > 1 && packets.size() == 513;
        protocolEdges(registries, packets.getFirst(), packets.get(1), first);
        PreviewStream.Result result = null;
        int i = 0;
        for (var part : packets) {
            result = receiver.accept(wire(part, registries), registries, i++);
            if (i == 12) {
                assert receiver.waiting() && receiver.partial().cells().size() == 11 * 4096;
                assert receiver.partial() == null && !receiver.expired(100) && receiver.expired(10_011);
            }
            if (i != 513) assert result == null;
        }
        assert result.full() && result.sequence() == 1 && !receiver.waiting();
        var cells = (SectionCells) result.snapshot().cells();
        assert cells.size() == 2_097_152 && cells.regions().size() == 512 && cells.bounds().getXSpan() == 128;
        assert cells.at(new BlockPos(-64, -64, -64)).state() == stone;
        assert cells.at(new BlockPos(63, 63, 63)).state() == stone && cells.at(new BlockPos(64, 0, 0)) == null;
        assert cells.getFirst() != null && cells.getLast() != null;
        assert receiver.accept(packets.getFirst(), registries, 3000) == null;
        System.out.println("PASS: 128 cubed, 2097152 retained terrain cells, 512 streamed sections, " + tick + " budgeted ticks");

        var diff = new HashMap<>(terrain);
        var edited = dense.clone();
        edited[1] = dirt;
        edited[2] = Blocks.BARREL.defaultBlockState();
        diff.put(BlockPos.ZERO, edited);
        var adjacent = BlockPos.ZERO.east(16);
        diff.remove(adjacent);
        var edit = new Sender(new Update(1, 2, true, first, 5, 2, true), registries, 1, sender.terrain(), diff);
        assert edit.count() == 3;
        var batch = new ArrayList<Part>();
        assert edit.send(++tick, budget, batch::add);
        assert receiver.accept(batch.getFirst(), registries, 3600) == null && receiver.partial() == null;
        assert receiver.accept(batch.get(1), registries, 3601) == null;
        var next = receiver.accept(batch.get(2), registries, 3602);
        assert next.ack() && next.revision() == 5;
        var changed = (SectionCells) next.snapshot().cells();
        assert changed.at(adjacent) == null && changed.at(BlockPos.ZERO.east()).state() == dirt;
        assert changed.at(BlockPos.ZERO.east(2)).state().is(Blocks.BARREL) && changed.devices().isEmpty();
        assert cells.at(BlockPos.ZERO.east()).state() == stone && cells.at(adjacent) != null;
        assert changed.sameTerrain(BlockPos.ZERO.west(16), cells) && !changed.sameTerrain(BlockPos.ZERO, cells);
        var status = new Sender(new Update(1, 2, false, new FactorySnapshot(900, true, List.of(), List.of(), List.of()), 5, 3),
                registries, 2, edit.terrain(), edit.terrain());
        assert status.count() == 1;
        batch.clear();
        status.send(++tick, budget, batch::add);
        var merged = receiver.accept(batch.getFirst(), registries, 3800);
        assert !merged.full() && merged.snapshot().running() && merged.snapshot().cells().size() == changed.size();
        assert merged.snapshot().cells() == changed; // No spatial index rebuild for a status-only frame.
        assert !merged.ack();
        System.out.println("PASS: single-section edit + tombstone + isolated receipt, immutable terrain reused on status");

        var corrupt = new Receiver();
        rejects(() -> corrupt.accept(packets.get(1), registries, 0));
        corrupt.clear();
        corrupt.accept(packets.getFirst(), registries, 0);
        rejects(() -> corrupt.accept(packets.get(2), registries, 1));
        rejects(() -> corrupt.accept(packets.get(1), registries, PreviewStream.TIMEOUT_MS));
        rejects(() -> new Part(1,2,1,1,0,0,1,1,new byte[65536]));
        rejects(() -> new Part(1,2,1,1,1,0,1,1,new byte[1]));
        corrupt.clear();
        corrupt.accept(packets.getFirst(), registries, 0);
        var malformed = new Part(1,2,4,1,0,1,1,513,new byte[10]);
        rejects(() -> corrupt.accept(malformed, registries, 1));
        corrupt.clear();
        corrupt.accept(packets.getFirst(), registries, 0);
        corrupt.accept(packets.get(1), registries, 1);
        rejects(() -> corrupt.accept(new Part(1,2,4,1,0,2,1,513,packets.get(1).bytes()), registries, 2));
        var newer = new Sender(new Update(1, 2, true, first, 6, 4), registries, 0, Map.of(), Map.of());
        batch.clear();
        newer.send(++tick, budget, batch::add);
        assert corrupt.accept(batch.getFirst(), registries, 3).snapshot().cells().isEmpty();
        assert corrupt.accept(packets.get(2), registries, 4) == null;
        rejects(() -> new SectionCells(Map.of(), List.of(new Cell(BlockPos.ZERO, gauge), new Cell(BlockPos.ZERO.east(128), link)), null));
        var overlap = Map.of(BlockPos.ZERO, new SectionCells.Terrain(BlockPos.ZERO, dense));
        rejects(() -> new SectionCells(overlap, List.of(new Cell(BlockPos.ZERO, gauge)), null));
        System.out.println("PASS: out-of-order, timeout, supersession, oversized frames, duplicate/overlapping regions and stale parts");
        splitManifest(registries, gauge, link);
    }

    private static void splitManifest(RegistryAccess registry, BlockState gauge, BlockState link) {
        var devices = new ArrayList<Cell>();
        var slots = new ArrayList<FactorySnapshot.Gauge>();
        var radios = new ArrayList<BlockPos>();
        for (int i = 0; i < 256; i++) {
            var p = new BlockPos(i % 32, 1, i / 32);
            devices.add(new Cell(p, link));
            radios.add(p);
        }
        for (int i = 0; i < 3072; i++) {
            var p = new BlockPos(i % 32, 0, i / 32);
            devices.add(new Cell(p, gauge));
            slots.add(new FactorySnapshot.Gauge(GaugeControls.endpoint(p), Items.STONE, 0, 0, 1, false, false,
                    false, List.of(), 1, true, 1, List.of(), radios, false, 0, false, false, false));
        }
        var view = new FactorySnapshot(0, false, devices, slots, List.of());
        var transfer = new Sender(new Update(2,3,true,view,1,1), registry, 0, Map.of(), Map.of());
        var budget = new Budget();
        var receiver = new Receiver();
        assert transfer.count() > 16; // Exercise a composite larger than Netty's default component limit.
        PreviewStream.Result result = null;
        for (int tick = 0; tick < 20 && result == null; tick++) {
            var sent = new ArrayList<Part>();
            transfer.send(tick, budget, sent::add);
            assert sent.size() <= 4;
            for (var p : sent) {
                result = receiver.accept(wire(p, registry), registry, tick);
                if (p.index() + 1 < p.manifest()) assert result == null && receiver.partial() == null;
            }
        }
        assert result != null && result.snapshot().gauges().equals(slots);
        System.out.println("PASS: composite multi-tick manifest with 3072 slots, 256 radios and wide indices");
    }

    private static void limits(RegistryAccess registries, BlockState gauge, BlockState radio, Item schematic) {
        assert FactoryLimits.blocks() == 2_097_152 && FactoryLimits.links() == 128 && FactoryLimits.panels() == 1024;
        var host = new TestHost();
        var id = UUID.randomUUID();
        var book = new LayoutBook(host, id, () -> {});
        var row = new LayoutBook.Layout();
        row.setStackInSlot(0, new ItemStack(schematic));
        book.keep(row);
        var supplies = new ItemStackHandler(5);
        supplies.setStackInSlot(0, new ItemStack(Items.STONE, 8));
        var stone = Blocks.STONE.defaultBlockState();
        assert book.editBlock(row, BlockPos.ZERO, stone, supplies, registries).isEmpty();
        assert book.editBlock(row, BlockPos.ZERO.east(127), stone, supplies, registries).isEmpty();
        assert book.editBlock(row, BlockPos.ZERO.east(128), stone, supplies, registries).equals("limit");
        try (var ignored = FactoryLimits.override(1,1,1)) {
            assert row.world().positionsView().size() == 2;
            assert book.editBlock(row, BlockPos.ZERO.north(), stone, supplies, registries).equals("limit");
            var pending = new FactoryWorld(host,id);
            assert pending.setBlock(BlockPos.ZERO,stone) && pending.setBlock(BlockPos.ZERO.west(),stone);
            assert book.install(row,pending,() -> { throw new AssertionError("charged over-limit import"); }).equals("limit");
            assert pending.isClosed() && row.world().positionsView().size() == 2;
            assert book.editBlock(row, BlockPos.ZERO, Blocks.AIR.defaultBlockState(), supplies, registries).isEmpty();
            assert supplies.getStackInSlot(0).getCount() == 7;
        } catch (Exception failure) { throw new AssertionError(failure); }
        assert FactoryLimits.blocks() == 2_097_152;
        book.releaseWorlds();
        System.out.println("PASS: default limits, fixed 128 side, admission recheck, lower cap permits removal and refunds");
    }
}
