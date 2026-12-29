package dev.factorycontroller;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;

import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock.PanelSlot;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition;
import com.simibubi.create.content.redstone.link.RedstoneLinkBlock;
import dev.factorycontroller.FactorySnapshot.Cell;
import dev.factorycontroller.FactorySnapshot.Gauge;
import dev.factorycontroller.FactorySnapshot.Material;
import dev.factorycontroller.FactorySnapshot.Update;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.levelgen.structure.BoundingBox;

/** One reassembled preview frame. Only full frames carry layout-local connections and materials. */
final class SnapshotCodec implements StreamCodec<RegistryFriendlyByteBuf, Update> {
    static final int MAX_BYTES = 12 * 1024 * 1024;
    private static final int MAX_DEVICES = FactoryImporter.MAX_PANELS + FactoryImporter.MAX_LINKS;
    // Some local mirrors still include small amounts of decor. Never scale this with world volume.
    private static final int MAX_LOCAL_CELLS = 8192;
    private static final PanelSlot[] SLOTS = PanelSlot.values();
    private static final int MAX_INPUTS = 9;

    private static void require(boolean valid) {
        if (!valid) throw new IllegalArgumentException("Invalid factory preview");
    }

    private static BoundingBox include(BoundingBox bounds, BlockPos pos) {
        require(Level.isInSpawnableBounds(pos) && BlockPos.of(pos.asLong()).equals(pos));
        if (bounds == null) return new BoundingBox(pos);
        bounds.encapsulate(pos);
        return bounds;
    }

    private static void item(Item item) {
        require(item != null && Item.getId(item) >= 0 && Item.byId(Item.getId(item)) == item);
    }

    static void validate(FactorySnapshot view, boolean full) {
        require(view.gameTime() >= 0 && view.cells().size() <= (full ? MAX_LOCAL_CELLS : FactoryImporter.MAX_LINKS)
                && view.gauges().size() <= FactoryImporter.MAX_PANELS
                && view.materials().size() <= (full ? MaterialPlan.MAX_LINES : 0));
        var positions = new HashSet<BlockPos>();
        var boards = new HashSet<BlockPos>();
        var radios = new HashMap<BlockPos, Integer>();
        BoundingBox bounds = null;
        for (var cell : view.cells()) {
            bounds = include(bounds, cell.pos());
            var state = cell.state();
            require(!state.is(net.minecraft.world.level.block.Blocks.STRUCTURE_VOID));
            require(positions.add(cell.pos()) && !state.isAir() && Block.stateById(Block.getId(state)) == state);
            if (state.getBlock() instanceof RedstoneLinkBlock) {
                radios.put(cell.pos(), radios.size());
                require(radios.size() <= FactoryImporter.MAX_LINKS);
                item(cell.first());
                item(cell.last());
            } else {
                require(full && cell.first() == Items.AIR && cell.last() == Items.AIR);
                if (state.getBlock() instanceof FactoryPanelBlock || Templates.block(state))
                    require(boards.add(cell.pos()) && boards.size() <= FactoryImporter.MAX_PANELS);
            }
        }
        var keys = new HashSet<FactoryPanelPosition>();
        var restockers = new HashMap<BlockPos, Boolean>();
        for (var gauge : view.gauges()) {
            var key = gauge.key();
            bounds = include(bounds, key.pos());
            require(key.slot() != null && keys.add(key) && !radios.containsKey(key.pos()) && (!full || boards.contains(key.pos())));
            var prior = restockers.put(key.pos(), gauge.restocker());
            require(prior == null || prior == gauge.restocker());
        }
        // A sparse frame can still span a huge volume. Match import and placement, including status-only keys.
        if (bounds != null) {
            int x = bounds.getXSpan(), y = bounds.getYSpan(), z = bounds.getZSpan();
            require(Math.max(x, Math.max(y, z)) <= FactoryImporter.MAX_SIDE && (long) x * y * z <= FactoryImporter.MAX_VOLUME);
        }
        // A dense graph can contain over two million edges. Reuse a stamp table, not a set per gauge.
        int[] linkedBy = new int[radios.size()];
        int gaugeIndex = 0;
        for (var g : view.gauges()) {
            item(g.item());
            if (g.device() != null) require(g.equals(Gauge.nativeGauge(g.key(), g.device(), g.inputs(), g.inputAmounts())));
            if (!g.pattern().isEmpty()) {
                require(full && g.crafting() && g.pattern().size() > 9 && ExtraGrid.valid(g.pattern().size(), g.extraWidth()));
                g.pattern().forEach(SnapshotCodec::item);
            }
            if (g.extraWidth() != 0) require(!g.pattern().isEmpty() && g.fluid() == null && !g.restocker());
            require(g.expiration() >= -1 && g.expiration() <= 30);
            require(g.stock() >= 0 && g.promised() >= 0 && g.unloaded() >= 0 && g.amount() >= 0 && g.target() >= 0);
            int max = g.device() != null && !g.device().type().path.equals("passive") ? 60 : g.fluid() == null ? 64 : FluidSettings.MAX;
            require(g.output() >= 1 && g.output() <= max);
            if (g.fluid() == null) require(g.amount() <= 100);
            else require(!g.demand() && g.fluid().target() == g.amount() && (g.item() == Items.AIR
                    || FluidGauges.proxy(g.item())));
            // Use the server's effective target, not a client stack reconstructed without components.
            if (g.item() == Items.AIR) require(g.target() == 0);
            else if (g.fluid() != null || g.upTo()) require(g.target() == g.amount());
            else require(g.target() >= g.amount() && g.target() <= g.amount() * 99
                    && (g.amount() == 0 || g.target() % g.amount() == 0));
            if (g.missingAddress()) require(g.amount() != 0 && (!full || g.restocker() || !g.inputs().isEmpty()));
            // A patch has no topology, even for slots whose unchanged inputs are needed for missingAddress.
            if (!full) {
                require(g.inputs().isEmpty() && g.inputAmounts().isEmpty() && g.links().isEmpty());
                continue;
            }
            require(g.inputs().size() <= MAX_INPUTS && g.inputAmounts().size() == g.inputs().size()
                    && g.links().size() <= radios.size() && new HashSet<>(g.inputs()).size() == g.inputs().size()
                    && keys.containsAll(g.inputs()) && !g.inputs().contains(g.key()));
            for (int amount : g.inputAmounts()) require(amount >= 1 && amount <= max);
            gaugeIndex++;
            for (var pos : g.links()) {
                Integer index = radios.get(pos);
                require(index != null && linkedBy[index] != gaugeIndex);
                linkedBy[index] = gaugeIndex;
            }
        }
        var seen = new HashSet<Item>();
        for (var line : view.materials()) {
            item(line.item());
            require(line.item() != Items.AIR && seen.add(line.item()) && line.required() > 0
                    && line.required() <= MaterialPlan.MAX_COUNT && line.paid() >= 0 && line.paid() <= MaterialPlan.MAX_COUNT);
        }
    }

    @Override public void encode(RegistryFriendlyByteBuf buf, Update packet) {
        var view = packet.view();
        require(packet.menuId() >= 0 && packet.viewId() >= 0 && packet.revision() >= 0 && packet.sequence() > 0
                && view.cells().size() <= MAX_DEVICES && (!packet.gaugeAck() || packet.full() && !view.running()));
        validate(view, packet.full());
        int start = buf.writerIndex();
        buf.writeVarInt(packet.menuId()).writeVarInt(packet.viewId());
        buf.writeVarLong(packet.revision()).writeVarLong(packet.sequence()).writeVarLong(view.gameTime());
        buf.writeByte((packet.full() ? 1 : 0) | (view.running() ? 2 : 0) | (packet.gaugeAck() ? 4 : 0));
        var radios = new HashMap<BlockPos, Integer>();
        buf.writeVarInt(view.cells().size());
        for (Cell cell : view.cells()) {
            buf.writeBlockPos(cell.pos()).writeVarInt(Block.getId(cell.state()));
            if (cell.state().getBlock() instanceof RedstoneLinkBlock) {
                radios.put(cell.pos(), radios.size());
                buf.writeVarInt(Item.getId(cell.first())).writeVarInt(Item.getId(cell.last()));
            }
        }
        buf.writeVarInt(view.gauges().size());
        for (Gauge g : view.gauges()) {
            writeKey(buf, g.key());
            buf.writeVarInt(Item.getId(g.item())).writeVarInt(g.stock()).writeVarInt(g.promised());
            buf.writeVarInt(g.unloaded()).writeVarInt(g.target());
            buf.writeVarInt(g.amount()).writeVarInt(g.output()).writeByte(g.expiration() + 1 | (g.demand() ? 32 : 0)
                    | (g.fluid() != null ? 64 : 0) | (g.device() != null ? 128 : 0));
            if (g.fluid() != null) g.fluid().write(buf);
            if (g.device() != null) g.device().write(buf);
            buf.writeByte((g.satisfied() ? 1 : 0) | (g.powered() ? 2 : 0) | (g.waiting() ? 4 : 0)
                    | (g.upTo() ? 8 : 0) | (g.crafting() ? 16 : 0) | (g.promisedSatisfied() ? 32 : 0)
                    | (g.restocker() ? 64 : 0) | (g.missingAddress() ? 128 : 0));
            if (!packet.full()) continue;
            if (g.crafting()) {
                buf.writeVarInt(g.pattern().size());
                if (!g.pattern().isEmpty()) buf.writeByte(g.extraWidth());
                for (var item : g.pattern()) buf.writeVarInt(Item.getId(item));
            }
            buf.writeByte(g.inputs().size());
            for (int i = 0; i < g.inputs().size(); i++) {
                writeKey(buf, g.inputs().get(i));
                buf.writeVarInt(g.inputAmounts().get(i));
            }
            buf.writeVarInt(g.links().size());
            for (var link : g.links()) buf.writeVarInt(radios.get(link));
        }
        if (packet.full()) {
            buf.writeVarInt(view.materials().size());
            for (Material line : view.materials())
                buf.writeVarInt(Item.getId(line.item())).writeVarLong(line.required()).writeVarLong(line.paid());
        }
        require(buf.writerIndex() - start <= MAX_BYTES);
    }

    private static void writeKey(RegistryFriendlyByteBuf buf, FactoryPanelPosition key) {
        buf.writeBlockPos(key.pos()).writeByte(key.slot().ordinal());
    }

    private static FactoryPanelPosition readKey(RegistryFriendlyByteBuf buf) {
        var pos = buf.readBlockPos();
        int slot = buf.readUnsignedByte();
        require(slot < SLOTS.length);
        return new FactoryPanelPosition(pos, SLOTS[slot]);
    }

    // This schema uses only non-negative VarInts/VarLongs. Reject high-bit overflow and overlong forms.
    static long number(FriendlyByteBuf buf, long max) {
        long result = 0;
        for (int shift = 0; shift <= 56; shift += 7) {
            int next = buf.readUnsignedByte();
            result |= (long) (next & 127) << shift;
            require(result <= max);
            if (next < 128) {
                require(shift == 0 || next != 0);
                return result;
            }
        }
        throw new IllegalArgumentException("Invalid factory preview number");
    }

    static int integer(FriendlyByteBuf buf) { return (int) number(buf, Integer.MAX_VALUE); }
    static Item readItem(RegistryFriendlyByteBuf buf) {
        int id = integer(buf);
        var item = Item.byId(id);
        require(item != null && Item.getId(item) == id);
        return item;
    }

    @Override public Update decode(RegistryFriendlyByteBuf buf) {
        require(buf.readableBytes() <= MAX_BYTES);
        int menu = integer(buf), view = integer(buf);
        long revision = number(buf, Long.MAX_VALUE), sequence = number(buf, Long.MAX_VALUE), time = number(buf, Long.MAX_VALUE);
        int flags = buf.readUnsignedByte();
        require(sequence > 0 && (flags < 4 || flags == 5));
        boolean full = (flags & 1) != 0;
        var cells = new ArrayList<Cell>();
        var radios = new ArrayList<BlockPos>();
        for (long i = number(buf, full ? MAX_DEVICES : FactoryImporter.MAX_LINKS); i > 0; i--) {
            var pos = buf.readBlockPos();
            int id = integer(buf);
            var state = Block.stateById(id);
            require(Block.getId(state) == id);
            if (state.getBlock() instanceof RedstoneLinkBlock) {
                require(radios.size() < FactoryImporter.MAX_LINKS);
                radios.add(pos);
                cells.add(new Cell(pos, state, readItem(buf), readItem(buf)));
            } else {
                require(full);
                cells.add(new Cell(pos, state));
            }
        }
        var gauges = new ArrayList<Gauge>();
        for (long i = number(buf, FactoryImporter.MAX_PANELS); i > 0; i--) gauges.add(readGauge(buf, radios, full));
        var materials = new ArrayList<Material>();
        if (full) for (long i = number(buf, MaterialPlan.MAX_LINES); i > 0; i--)
            materials.add(new Material(readItem(buf), number(buf, MaterialPlan.MAX_COUNT), number(buf, MaterialPlan.MAX_COUNT)));
        require(!buf.isReadable());
        var snapshot = new FactorySnapshot(time, (flags & 2) != 0, cells, gauges, materials);
        validate(snapshot, full);
        return new Update(menu, view, full, snapshot, revision, sequence, (flags & 4) != 0);
    }

    private static Gauge readGauge(RegistryFriendlyByteBuf buf, List<BlockPos> radios, boolean full) {
        var key = readKey(buf);
        var item = readItem(buf);
        int stock = integer(buf), promised = integer(buf), unloaded = integer(buf), target = integer(buf);
        int amount = integer(buf), output = integer(buf), settings = buf.readUnsignedByte();
        require((settings & 192) != 192);
        var fluid = (settings & 64) == 0 ? null : FluidSettings.read(buf);
        var device = (settings & 128) == 0 ? null : NativeFrame.read(buf);
        int flags = buf.readUnsignedByte();
        List<Item> pattern = List.of();
        int extraWidth = 0;
        if (full && (flags & 16) != 0) {
            int cells = (int) number(buf, PanelForm.MAX_CELLS);
            if (cells != 0) extraWidth = buf.readUnsignedByte();
            pattern = new ArrayList<>(cells);
            for (int i = 0; i < cells; i++) pattern.add(readItem(buf));
        }
        int count = full ? buf.readUnsignedByte() : 0;
        require(count <= MAX_INPUTS);
        var inputs = new ArrayList<FactoryPanelPosition>(count);
        var amounts = new ArrayList<Integer>(count);
        for (int i = 0; i < count; i++) {
            inputs.add(readKey(buf));
            amounts.add(integer(buf));
        }
        int size = full ? (int) number(buf, radios.size()) : 0;
        var links = new ArrayList<BlockPos>(size);
        for (int i = 0; i < size; i++) {
            int index = (int) number(buf, radios.size() - 1);
            links.add(radios.get(index));
        }
        return new Gauge(key, item, stock, promised, target, (flags & 1) != 0, (flags & 2) != 0,
                (flags & 4) != 0, inputs, amount, (flags & 8) != 0, output, amounts, links, (flags & 16) != 0,
                unloaded, (flags & 32) != 0, (flags & 64) != 0, (flags & 128) != 0, (settings & 31) - 1, (settings & 32) != 0, fluid, pattern, extraWidth, device);
    }
}
