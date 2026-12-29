package dev.factorycontroller;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBehaviour;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock.PanelSlot;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlockEntity;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelConnection;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition;
import com.simibubi.create.content.redstone.link.RedstoneLinkBlock;
import com.simibubi.create.foundation.utility.CreateLang;
import dev.factorycontroller.FactorySnapshot.Cell;
import dev.factorycontroller.FactorySnapshot.Gauge;
import dev.factorycontroller.FactorySnapshot.Material;
import dev.factorycontroller.FactorySnapshot.Update;
import io.netty.buffer.Unpooled;
import net.createmod.catnip.levelWrappers.SchematicLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.AttachFace;

/** Real Create behaviour -> bounded packet -> separate client-side Create behaviour, with no game or GL. */
final class SnapshotCheck {
    private static final BlockPos POS = new BlockPos(-7, 4, 6);
    private final RegistryAccess registries;

    private SnapshotCheck(RegistryAccess registries) { this.registries = registries; }

    static void run(RegistryAccess registries, BlockState gauge, BlockState link) {
        NativeFlowCheck.Projections.check(registries);
        var check = new SnapshotCheck(registries);
        check.readOnly(gauge);
        check.mirror(gauge, link);
        check.malformed(gauge, link);
        check.bounds();
        check.limits(gauge, link);
    }

    private byte[] encode(Update packet) {
        var buf = new RegistryFriendlyByteBuf(Unpooled.buffer(128, SnapshotCodec.MAX_BYTES), registries);
        try {
            Update.CODEC.encode(buf, packet);
            byte[] frame = new byte[buf.readableBytes()];
            buf.readBytes(frame);
            return frame;
        } finally { buf.release(); }
    }

    private Update decode(byte[] frame) {
        var buf = new RegistryFriendlyByteBuf(Unpooled.wrappedBuffer(frame), registries);
        try {
            var packet = Update.CODEC.decode(buf);
            assert !buf.isReadable();
            return packet;
        } finally { buf.release(); }
    }

    private Update roundTrip(Update packet) {
        var result = decode(encode(packet));
        assert result.equals(packet) && result.view() != packet.view();
        return result;
    }

    private static void reject(Runnable operation) {
        try {
            operation.run();
            throw new AssertionError("Invalid preview accepted");
        } catch (IllegalArgumentException | IndexOutOfBoundsException expected) { }
    }

    private static void rejectCount(RegistryFriendlyByteBuf buf) {
        // These frames stop right after the count. Reading even one row would throw an underflow instead.
        try {
            Update.CODEC.decode(buf);
            throw new AssertionError("Out-of-range count accepted");
        } catch (IllegalArgumentException expected) { }
    }

    // Store samples through Create's own reader. These values deliberately differ from the absent live network.
    private void seed(FactoryPanelBehaviour panel, int stock, int promised, int unloaded) {
        var report = new CompoundTag();
        panel.write(report, registries, true);
        var data = report.getCompound(CreateLang.asId(panel.slot.name()));
        data.putInt("LastLevel", stock);
        data.putInt("LastPromised", promised);
        data.putInt("LastUnloadedLinks", unloaded);
        panel.read(report, registries, true);
    }

    private void readOnly(BlockState gauge) {
        var world = new FactoryWorld(new TestHost(), UUID.randomUUID());
        try {
            assert world.setBlock(POS, gauge);
            var board = world.boardAt(POS);
            var probe = new FactoryPanelBehaviour(board, PanelSlot.TOP_LEFT) {
                @Override public void write(CompoundTag tag, net.minecraft.core.HolderLookup.Provider lookup, boolean client) {
                    throw new AssertionError("A preview must not invoke native or add-on write hooks");
                }
            };
            probe.active = true;
            var previous = board.panels.put(probe.slot, probe);
            try {
                assert FactorySnapshot.capture(world, true).gauges().size() == 1;
                probe.recipeOutput = 65;
                reject(() -> FactorySnapshot.capture(world, false));
            } finally { board.panels.put(probe.slot, previous); }
            System.out.println("PASS: valid and rejected snapshots avoid all production gauge serialization hooks");
        } finally { world.release(); }
    }

    private void mirror(BlockState gauge, BlockState link) {
        var world = new FactoryWorld(new TestHost(), UUID.randomUUID());
        var client = new SchematicLevel(BlockPos.ZERO, new TestHost(true));
        var key = new FactoryPanelPosition(POS, PanelSlot.TOP_LEFT);
        var radio = POS.east();
        try {
            assert world.setBlock(POS, gauge) && world.setBlock(radio, link);
            assert client.setBlock(POS, gauge, 0);
            var source = world.boardAt(POS);
            var copy = (FactoryPanelBlockEntity) client.getBlockEntity(POS);
            assert copy != null && copy != source;
            for (var slot : PanelSlot.values()) assert world.enablePanel(new FactoryPanelPosition(POS, slot));
            var panel = source.panels.get(key.slot());
            var mirror = copy.panels.get(key.slot());
            var iron = new ItemStack(Items.IRON_INGOT);
            iron.set(DataComponents.CUSTOM_NAME, Component.literal("private-name"));
            assert panel.setFilter(iron) && world.configureLink(radio, iron, new ItemStack(Items.GOLD_INGOT));
            panel.count = 100;
            panel.upTo = true;
            panel.recipeOutput = 64;
            panel.promisedSatisfied = true;
            panel.recipeAddress = "private-line";
            panel.activeCraftingArrangement = Collections.nCopies(9, iron);
            seed(panel, 80, 20, 3);
            panel.forceClearPromises = true;
            var other = source.panels.get(PanelSlot.TOP_RIGHT);
            assert other.setFilter(new ItemStack(Items.STONE));
            other.upTo = false;
            other.count = 2;
            for (var slot : List.of(PanelSlot.TOP_RIGHT, PanelSlot.BOTTOM_LEFT, PanelSlot.BOTTOM_RIGHT)) {
                var from = new FactoryPanelPosition(POS, slot);
                panel.targetedBy.put(from, new FactoryPanelConnection(from, slot.ordinal() + 1));
            }
            panel.targetedByLinks.put(radio, new FactoryPanelConnection(new FactoryPanelPosition(radio, key.slot()), 1));
            world.start(Level.OVERWORLD, new BlockPos(39112, 16, -60031));
            source.redraw = true;
            var full = roundTrip(new Update(7, 21, true, FactorySnapshot.capture(world, true), 41, 100));
            assert source.redraw && panel.forceClearPromises && world.gameTime() == 0;
            var view = full.view();
            var value = view.gauges().stream().filter(g -> g.key().equals(key)).findFirst().orElseThrow();
            assert value.crafting() && value.links().equals(List.of(radio)) && !value.missingAddress();
            assert value.inputs().equals(new ArrayList<>(panel.targetedBy.keySet()));
            for (int i = 0; i < value.inputs().size(); i++)
                assert value.inputAmounts().get(i) == panel.targetedBy.get(value.inputs().get(i)).amount;
            var channel = view.cells().stream().filter(c -> c.pos().equals(radio)).findFirst().orElseThrow();
            assert channel.first() == Items.IRON_INGOT && channel.last() == Items.GOLD_INGOT;
            assert view.gauges().stream().anyMatch(g -> !g.upTo() && g.amount() == 2 && g.target() == 128);
            reject(() -> view.applyTo(source, registries));
            view.applyTo(copy, registries);
            assert copy.activePanels() == 4 && mirror.getLevelInStorage() == 80 && mirror.getPromised() == 20;
            assert mirror.getUnloadedLinks() == 3 && mirror.getAmount() == 100 && mirror.upTo && mirror.recipeOutput == 64;
            assert !mirror.satisfied && mirror.promisedSatisfied && !mirror.redstonePowered;
            assert mirror.getFilter().is(Items.IRON_INGOT) && !mirror.getFilter().has(DataComponents.CUSTOM_NAME);
            assert !world.frequency().equals(mirror.network) && mirror.recipeAddress.isEmpty();
            assert mirror.targetedBy.isEmpty() && mirror.targetedByLinks.isEmpty() && mirror.activeCraftingArrangement.isEmpty();
            assert copy.panels.get(PanelSlot.BOTTOM_RIGHT).getFilter().isEmpty();
            assert FactoryLogistics.target(copy.panels.get(PanelSlot.TOP_RIGHT)) == 128;

            // Changing every private value without changing its public projection must yield identical bytes.
            var before = new Update(7, 21, false, SnapshotDelta.between(view, FactorySnapshot.capture(world, false)));
            panel.network = UUID.randomUUID();
            panel.recipeAddress = "other-route";
            panel.activeCraftingArrangement = Collections.nCopies(9, new ItemStack(Items.DIAMOND));
            assert panel.setFilter(new ItemStack(Items.IRON_INGOT));
            assert world.configureLink(radio, new ItemStack(Items.IRON_INGOT), new ItemStack(Items.GOLD_INGOT));
            world.start(Level.NETHER, new BlockPos(-80000, 20, 70000));
            source.redraw = false;
            var after = roundTrip(new Update(7, 21, false, SnapshotDelta.between(view, FactorySnapshot.capture(world, false))));
            assert Arrays.equals(encode(before), encode(after)) && !source.redraw;
            assert after.view().gauges().isEmpty() && after.view().cells().isEmpty() && after.view().materials().isEmpty();
            assert after.merge(null) == null && after.merge(view).cells() == view.cells();
            assert after.merge(view).gauges() == view.gauges();
            assert after.merge(new FactorySnapshot(1, true, view.cells(), view.gauges(), view.materials())) == null;

            var devices = FactorySnapshot.devices(world, true);
            assert FactorySnapshot.status(world, devices) == devices;
            seed(panel, 100, 0, 0);
            panel.satisfied = panel.redstonePowered = panel.waitingForNetwork = true;
            panel.recipeAddress = "";
            var sampled = FactorySnapshot.status(world, devices);
            assert sampled.cells() == devices.cells() && sampled.gauges() != devices.gauges();
            assert sampled.equals(FactorySnapshot.devices(world, true));
            assert FactorySnapshot.status(world, sampled) == sampled;
            for (int i = 0; i < devices.gauges().size(); i++) {
                var old = devices.gauges().get(i);
                if (!old.key().equals(key)) assert old == sampled.gauges().get(i);
            }
            var single = roundTrip(new Update(7, 21, false,
                    SnapshotDelta.between(view, FactorySnapshot.capture(world, false)), 41, 101));
            assert single.view().gauges().size() == 1 && single.view().cells().isEmpty();
            var changed = single.view().gauges().getFirst();
            assert changed.missingAddress() && !changed.restocker() && changed.inputs().isEmpty();
            var middle = single.merge(view);
            assert middle.cells() == view.cells() && middle.gauges().stream().anyMatch(g -> g.key().equals(key)
                    && g.missingAddress() && g.inputs().equals(value.inputs()));
            source.restocker = true;
            assert world.configureLink(radio, ItemStack.EMPTY, new ItemStack(Items.APPLE));
            var status = roundTrip(new Update(7, 21, false,
                    SnapshotDelta.between(middle, FactorySnapshot.capture(world, false)), 41, 102));
            assert status.view().gauges().size() == 4 && status.view().cells().size() == 1;
            assert status.merge(new FactorySnapshot(0, true, List.of(channel), List.of(), List.of())) == null;
            assert status.merge(new FactorySnapshot(0, true, List.of(new Cell(POS, gauge)), List.of(), List.of())) == null;
            var updated = status.merge(middle);
            assert updated.materials() == view.materials() && updated.cells() != view.cells();
            assert updated.cells().stream().anyMatch(c -> c.pos().equals(radio) && c.last() == Items.APPLE);
            assert updated.gauges().stream().anyMatch(g -> g.key().equals(key) && g.missingAddress()
                    && g.inputs().equals(value.inputs()) && g.inputAmounts().equals(value.inputAmounts()) && g.links().equals(value.links()));
            updated.applyTo(copy, registries);
            assert copy.restocker && mirror.getLevelInStorage() == 100 && mirror.getPromised() == 0;
            assert mirror.satisfied && mirror.redstonePowered && mirror.waitingForNetwork && mirror.getUnloadedLinks() == 0;
            // Slot removal is a layout change, never an omitted field of a sparse status packet.
            panel.active = false;
            var fewer = FactorySnapshot.capture(world, true);
            reject(() -> SnapshotDelta.between(updated, fewer));
            roundTrip(new Update(7, 21, true, fewer)).view().applyTo(copy, registries);
            assert !mirror.isActive() && copy.activePanels() == 3 && copy.panels.get(PanelSlot.TOP_RIGHT).getAmount() == 2;
            for (var entry : source.panels.values()) entry.active = false;
            roundTrip(new Update(7, 21, true, FactorySnapshot.capture(world, true))).view().applyTo(copy, registries);
            assert copy.activePanels() == 0 && !copy.restocker;

            // An invalid graph is not truncated or exported. A failing sample must not consume Redraw either.
            panel.active = source.redraw = true;
            reject(() -> FactorySnapshot.capture(world, false));
            assert source.redraw && panel.forceClearPromises && panel.targetedBy.size() == 3;
            System.out.println("PASS: native four-slot snapshot, 80+20 -> 100+0, privacy, ordered inputs, stale deltas and clearing");
        } finally { world.release(); }
    }

    private void change(byte[] valid, int index, int value) {
        var bytes = valid.clone();
        bytes[index] = (byte) value;
        reject(() -> decode(bytes));
    }

    private void malformed(BlockState gauge, BlockState link) {
        var empty = FactorySnapshot.capture(null, true);
        reject(() -> encode(new Update(1, 2, true, empty, -1, 1)));
        reject(() -> encode(new Update(1, 2, true, empty, 1, 0)));
        var cell = new Cell(POS, gauge);
        reject(() -> encode(new Update(1, 2, true, new FactorySnapshot(0, false, List.of(cell, cell), List.of(), List.of()))));
        reject(() -> encode(new Update(1, 2, false, new FactorySnapshot(0, false, List.of(cell), List.of(), List.of()))));
        reject(() -> encode(new Update(1, 2, true, new FactorySnapshot(0, false, List.of(), List.of(),
                List.of(new Material(Items.AIR, 1, 0))))));
        // One unfiltered gauge, no cells or inputs. Each header/count/ID here is a single byte.
        var blank = new Gauge(new FactoryPanelPosition(POS, PanelSlot.TOP_LEFT), Items.AIR, 0, 0, 0,
                false, false, false, List.of(), 0, false, 1, List.of(), List.of(), false, 0, false, false, false);
        var status = new FactorySnapshot(0, false, List.of(), List.of(blank), List.of());
        reject(() -> encode(new Update(1, 2, true, status)));
        var bytes = encode(new Update(1, 2, false, status));
        assert decode(bytes).view().equals(status) && bytes.length == 26;
        for (int n = 0; n < bytes.length; n++) {
            var shorter = Arrays.copyOf(bytes, n);
            reject(() -> decode(shorter));
        }
        reject(() -> decode(Arrays.copyOf(bytes, bytes.length + 1)));
        reject(() -> decode(new byte[SnapshotCodec.MAX_BYTES + 1]));
        reject(() -> decode(new byte[] { (byte) 0x80, 0, 2, 0, 1, 0, 0, 0, 0 }));
        change(bytes, 3, 0);   // zero sequence
        change(bytes, 5, 4);   // a delta cannot acknowledge a successful edit
        change(bytes, 5, 8);   // reserved header bit
        change(bytes, 16, 4);  // fifth slot
        change(bytes, 22, 101);
        change(bytes, 23, 0);  // zero recipe output
        change(bytes, 24, 64); // unassigned settings bits
        change(bytes, 24, 254);
        change(bytes, 25, 128); // missing address at zero demand
        var full = new FactorySnapshot(0, false, List.of(cell), List.of(blank), List.of());
        var complete = encode(new Update(1, 2, true, full));
        change(complete, complete.length - 3, 10); // tenth input
        change(complete, complete.length - 2, 1);  // radio reference with an empty table
        var radio = new Cell(POS.east(), link);
        var wired = new Gauge(blank.key(), Items.AIR, 0, 0, 0, false, false, false, List.of(),
                1, false, 1, List.of(), List.of(radio.pos()), false, 0, false, false, false);
        var graph = new FactorySnapshot(0, false, List.of(cell, radio), List.of(wired), List.of());
        var wire = encode(new Update(1, 2, true, graph));
        change(wire, wire.length - 2, 1); // index == radio count
        var secondRadio = new Cell(POS.west(), link);
        var duplicate = new Gauge(blank.key(), Items.AIR, 0, 0, 0, false, false, false, List.of(),
                1, false, 1, List.of(), List.of(radio.pos(), radio.pos()), false, 0, false, false, false);
        reject(() -> encode(new Update(1, 2, true,
                new FactorySnapshot(0, false, List.of(cell, radio, secondRadio), List.of(duplicate), List.of()))));
        var bill = List.of(new Material(Items.STONE, 1, 0));
        reject(() -> encode(new Update(1, 2, false, new FactorySnapshot(0, false, List.of(), List.of(), bill))));
        var legacy = new FactorySnapshot(0, false, List.of(radio, cell, new Cell(POS.below(), Blocks.STONE.defaultBlockState())),
                graph.gauges(), bill);
        var clock = SnapshotDelta.between(legacy, new FactorySnapshot(1, true, graph.cells(), graph.gauges(), List.of()));
        assert clock.cells().isEmpty() && clock.gauges().isEmpty() && clock.materials().isEmpty();
        var tick = roundTrip(new Update(1, 2, false, clock)).merge(legacy);
        assert tick.gameTime() == 1 && tick.running() && tick.cells() == legacy.cells() && tick.materials() == legacy.materials();
        reject(() -> encode(new Update(1, 2, false, new FactorySnapshot(0, false, List.of(radio), List.of(wired), List.of()))));
        reject(() -> SnapshotDelta.between(graph, new FactorySnapshot(0, false, graph.cells(), List.of(blank), List.of())));
        var wrongMode = new Cell(radio.pos(), link.cycle(RedstoneLinkBlock.RECEIVER));
        var badRadio = new FactorySnapshot(0, false, List.of(wrongMode), List.of(), List.of());
        assert SnapshotDelta.apply(graph, badRadio) == null;
        assert SnapshotDelta.apply(graph, new FactorySnapshot(0, false, List.of(secondRadio), List.of(), List.of())) == null;
        assert SnapshotDelta.apply(graph, new FactorySnapshot(0, false, List.of(radio, radio), List.of(), List.of())) == null;
        var missing = bytes.clone();
        missing[22] = 1;
        missing[25] = (byte) 128; // no input on the baseline and not a restocker
        assert decode(missing).merge(full) == null;
        var unknown = bytes.clone();
        unknown[16] = (byte) PanelSlot.TOP_RIGHT.ordinal();
        assert decode(unknown).merge(full) == null;
        var second = decode(unknown).view().gauges().getFirst();
        var pair = new FactorySnapshot(0, false, List.of(cell), List.of(blank, second), List.of());
        var partial = bytes.clone();
        partial[25] = 64; // restocker is a board property; both slots must agree after merging
        assert decode(partial).merge(pair) == null;
        assert SnapshotDelta.apply(pair, new FactorySnapshot(0, false, List.of(), List.of(blank, blank), List.of())) == null;
        var invalid = new RegistryFriendlyByteBuf(Unpooled.buffer(), registries);
        try {
            invalid.writeBytes(bytes, 0, 17);
            invalid.writeVarInt(Integer.MAX_VALUE); // Item.byId must not silently map bad IDs to air.
            invalid.writeBytes(bytes, 18, bytes.length - 18);
            reject(() -> Update.CODEC.decode(invalid));
            invalid.clear();
            invalid.writeBytes(bytes, 0, 5);
            invalid.writeByte(1);
            invalid.writeVarInt(1).writeBlockPos(POS).writeVarInt(Integer.MAX_VALUE);
            invalid.writeVarInt(0).writeVarInt(0);
            reject(() -> Update.CODEC.decode(invalid));
            invalid.clear();
            invalid.writeBytes(wire, 0, wire.length - 2);
            invalid.writeByte(0x80).writeByte(0).writeByte(0); // non-canonical zero radio index
            reject(() -> Update.CODEC.decode(invalid));
            invalid.clear();
            invalid.writeBytes(complete, 0, 6);
            invalid.writeVarInt(FactoryImporter.MAX_PANELS + FactoryImporter.MAX_LINKS + 1);
            rejectCount(invalid);
            invalid.clear();
            invalid.writeBytes(bytes, 0, 6);
            invalid.writeVarInt(FactoryImporter.MAX_LINKS + 1);
            rejectCount(invalid);
            invalid.clear();
            invalid.writeBytes(bytes, 0, 7);
            invalid.writeVarInt(FactoryImporter.MAX_PANELS + 1);
            rejectCount(invalid);
            invalid.clear();
            invalid.writeBytes(complete, 0, complete.length - 1);
            invalid.writeVarInt(MaterialPlan.MAX_LINES + 1);
            rejectCount(invalid);
            invalid.clear();
            invalid.writeBytes(complete, 0, complete.length - 1);
            invalid.writeVarInt(1).writeVarInt(net.minecraft.world.item.Item.getId(Items.STONE))
                    .writeVarLong(MaterialPlan.MAX_COUNT + 1);
            rejectCount(invalid);
        } finally { invalid.release(); }
        System.out.println("PASS: invalid preview headers, size, truncation, trailing data, positions, fields and registry IDs rejected");
    }

    private static Update corners(BlockPos from, BlockPos to) {
        var stone = Blocks.STONE.defaultBlockState();
        var cells = List.of(new Cell(from, stone), new Cell(to, stone));
        return new Update(1, 2, true, new FactorySnapshot(0, false, cells, List.of(), List.of()));
    }

    private void bounds() {
        var last = POS.offset(127, 127, 127); // 128 cubed, exactly MAX_VOLUME
        roundTrip(corners(POS, last));
        reject(() -> encode(corners(POS, POS.east(128))));
        reject(() -> encode(corners(POS, last.above())));
        reject(() -> encode(corners(POS, new BlockPos(30_000_000, 4, 6))));
        for (var invalid : List.of(POS.west(), POS.below())) {
            var bytes = encode(corners(POS, last));
            // Header and cell count are seven one-byte fields. Change only the first packed position.
            java.nio.ByteBuffer.wrap(bytes).putLong(7, invalid.asLong());
            reject(() -> decode(bytes));
        }
        System.out.println("PASS: sparse preview side and volume limits on encode/decode, including exact boundary");
    }

    private void limits(BlockState gauge, BlockState link) {
        assert FactoryImporter.MAX_PANELS == 4096 && FactoryImporter.MAX_LINKS == 512;
        assert SnapshotCodec.MAX_BYTES == 12 * 1024 * 1024 && MaterialPlan.MAX_LINES == 16384;
        var cells = new ArrayList<Cell>();
        var radios = new ArrayList<BlockPos>();
        var keys = new ArrayList<FactoryPanelPosition>();
        var gauges = new ArrayList<Gauge>();
        // Synthetic worst case for the wire format (not a claim about physical placement ranges).
        var floor = gauge.setValue(FactoryPanelBlock.FACE, AttachFace.FLOOR);
        var channel = link.setValue(RedstoneLinkBlock.FACING, FactoryPanelBlock.connectedDirection(floor));
        for (int i = 0; i < FactoryImporter.MAX_PANELS; i++) {
            var pos = new BlockPos(i % 64, 0, i / 64);
            cells.add(new Cell(pos, floor));
            keys.add(new FactoryPanelPosition(pos, PanelSlot.TOP_LEFT));
        }
        roundTrip(new Update(3, 2, true, new FactorySnapshot(0, false, cells, List.of(), List.of()), 4, 8, true));
        cells.add(new Cell(new BlockPos(0, 0, 64), gauge));
        reject(() -> encode(new Update(3, 2, true, new FactorySnapshot(0, false, cells, List.of(), List.of()))));
        cells.removeLast();
        for (int i = 0; i < FactoryImporter.MAX_LINKS; i++) {
            var pos = new BlockPos(i % 64, 0, 64 + i / 64);
            radios.add(pos);
            cells.add(new Cell(pos, channel, Items.APPLE, Items.IRON_INGOT));
        }
        var allLinks = List.copyOf(radios);
        for (var key : keys) {
            var inputs = keys.stream().filter(other -> !other.equals(key)).limit(9).toList();
            gauges.add(new Gauge(key, Items.STONE, Integer.MAX_VALUE, Integer.MAX_VALUE, 6400,
                    true, true, true, inputs, 100, false, 64, Collections.nCopies(9, 64), allLinks,
                    false, Integer.MAX_VALUE, true, false, true));
        }
        var large = new FactorySnapshot(Long.MAX_VALUE - 1, true, cells, gauges,
                List.of(new Material(Items.STONE, MaterialPlan.MAX_COUNT, 0), new Material(Items.COMPARATOR, 4096, MaterialPlan.MAX_COUNT)));
        var frame = new Update(1, 2, true, large, Long.MAX_VALUE, Long.MAX_VALUE);
        var bytes = encode(frame);
        var decoded = decode(bytes);
        assert bytes.length > 1024 * 1024 && bytes.length <= SnapshotCodec.MAX_BYTES && frame.equals(decoded);
        cells.add(new Cell(new BlockPos(0, 1, 0), Blocks.STONE.defaultBlockState()));
        reject(() -> encode(new Update(1, 2, true, new FactorySnapshot(0, false, cells, gauges, List.of()))));
        cells.removeLast();
        gauges.add(gauges.getFirst());
        reject(() -> encode(new Update(1, 2, true, new FactorySnapshot(0, false, large.cells(), gauges, List.of()))));
        gauges.removeLast();
        reject(() -> encode(new Update(1, 2, true, new FactorySnapshot(0, false, List.of(), List.of(),
                List.of(new Material(Items.STONE, MaterialPlan.MAX_COUNT + 1, 0))))));

        var last = cells.getLast();
        cells.set(cells.size() - 1, new Cell(last.pos(), channel.cycle(RedstoneLinkBlock.POWERED), last.first(), last.last()));
        for (int i = 0; i < 1024; i++) {
            var g = gauges.get(i);
            gauges.set(i, new Gauge(g.key(), g.item(), i, g.promised(), g.target(), g.satisfied(), g.powered(),
                    g.waiting(), g.inputs(), g.amount(), g.upTo(), g.output(), g.inputAmounts(), g.links(), g.crafting(),
                    g.unloaded(), g.promisedSatisfied(), g.restocker(), g.missingAddress()));
        }
        var now = new FactorySnapshot(Long.MAX_VALUE, false, cells, gauges, large.materials());
        var patch = SnapshotDelta.between(large, now);
        assert patch.gauges().size() == 1024 && patch.cells().equals(List.of(cells.getLast())) && patch.materials().isEmpty();
        assert patch.gauges().stream().allMatch(g -> g.inputs().isEmpty() && g.links().isEmpty() && g.inputAmounts().isEmpty());
        var status = new Update(1, 2, false, patch, 4, 8);
        var sparse = encode(status);
        assert sparse.length < 40 * 1024 && decode(sparse).equals(status);
        var merged = decode(sparse).merge(decoded.view());
        assert now.equals(merged) && merged.gauges().get(1024) == decoded.view().gauges().get(1024);
        assert merged.gauges().getFirst().links() == decoded.view().gauges().getFirst().links();
        assert decoded.view().equals(large) && merged.materials() == decoded.view().materials();
        var unchanged = SnapshotDelta.between(now, now);
        assert unchanged.cells().isEmpty() && unchanged.gauges().isEmpty() && unchanged.materials().isEmpty();
        assert roundTrip(new Update(1, 2, false, unchanged)).merge(merged).equals(now);
        reject(() -> SnapshotDelta.between(now, large));
        System.out.println("PASS: 4096 gauges, 512 radios and 2097152 edges: " + bytes.length
                + " bytes; 1024 changed slots + 1 radio without topology: " + sparse.length + " bytes");
    }
}
