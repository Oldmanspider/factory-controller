package dev.factorycontroller;

import java.util.ArrayList;
import java.util.List;

import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBehaviour;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlockEntity;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition;
import com.simibubi.create.content.redstone.link.RedstoneLinkBlock;
import com.simibubi.create.foundation.utility.CreateLang;
import net.createmod.catnip.levelWrappers.SchematicLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.state.BlockState;

/** Read-only display data. No network UUID, address, stack components or BE tags cross the wire. */
record FactorySnapshot(long gameTime, boolean running, List<Cell> cells, List<Gauge> gauges, List<Material> materials) {
    FactorySnapshot {
        if (!(cells instanceof SectionCells)) cells = List.copyOf(cells);
        gauges = List.copyOf(gauges);
        materials = List.copyOf(materials);
    }

    record Cell(BlockPos pos, BlockState state, Item first, Item last) {
        Cell(BlockPos pos, BlockState state) { this(pos, state, Items.AIR, Items.AIR); }
        Cell { pos = pos.immutable(); }
    }
    record Material(Item item, long required, long paid) {}
    record Gauge(FactoryPanelPosition key, Item item, int stock, int promised, int target,
                 boolean satisfied, boolean powered, boolean waiting, List<FactoryPanelPosition> inputs,
                 int amount, boolean upTo, int output, List<Integer> inputAmounts, List<BlockPos> links,
                 boolean crafting, int unloaded, boolean promisedSatisfied, boolean restocker, boolean missingAddress,
                  int expiration, boolean demand, FluidSettings fluid, List<Item> pattern, int extraWidth, NativeFrame device) {
        Gauge(FactoryPanelPosition key, Item item, int stock, int promised, int target,
              boolean satisfied, boolean powered, boolean waiting, List<FactoryPanelPosition> inputs,
              int amount, boolean upTo, int output, List<Integer> inputAmounts, List<BlockPos> links,
              boolean crafting, int unloaded, boolean promisedSatisfied, boolean restocker, boolean missingAddress,
              int expiration, boolean demand, FluidSettings fluid, List<Item> pattern, int extraWidth) {
            this(key, item, stock, promised, target, satisfied, powered, waiting, inputs, amount, upTo, output,
                    inputAmounts, links, crafting, unloaded, promisedSatisfied, restocker, missingAddress, expiration, demand,
                    fluid, pattern, extraWidth, null);
        }
        static Gauge nativeGauge(FactoryPanelPosition key, NativeFrame frame, List<FactoryPanelPosition> inputs) {
            return nativeGauge(key, frame, inputs, java.util.Collections.nCopies(inputs.size(), 1));
        }
        static Gauge nativeGauge(FactoryPanelPosition key, NativeFrame frame, List<FactoryPanelPosition> inputs, List<Integer> ports) {
            var view = frame.projection();
            return new Gauge(key, view == null ? Items.AIR : view.icon(), 0, 0, 0, frame.output() != 0, false, false, inputs, 0, true, view == null ? 1 : view.output(),
                    ports, List.of(), false, 0, false, false, false,
                    view == null ? -1 : view.expiration(), false, null, List.of(), 0, frame);
        }
        Gauge(FactoryPanelPosition key, Item item, int stock, int promised, int target,
              boolean satisfied, boolean powered, boolean waiting, List<FactoryPanelPosition> inputs,
              int amount, boolean upTo, int output, List<Integer> inputAmounts, List<BlockPos> links,
              boolean crafting, int unloaded, boolean promisedSatisfied, boolean restocker, boolean missingAddress,
              int expiration, boolean demand, FluidSettings fluid) {
            this(key, item, stock, promised, target, satisfied, powered, waiting, inputs, amount, upTo, output,
                    inputAmounts, links, crafting, unloaded, promisedSatisfied, restocker, missingAddress, expiration, demand, fluid, List.of(), 0);
        }
        // Item icons only. Neither private components nor the address leave the server.
        static List<Item> icons(List<?> cells) {
            return cells.size() <= 9 ? List.of() : cells.stream().map(cell -> ((ItemStack) cell).getItem()).toList();
        }
        List<ItemStack> displayCraft() {
            if (pattern.isEmpty()) return crafting ? List.of(ItemStack.EMPTY) : List.of();
            return pattern.stream().map(item -> item == Items.AIR ? ItemStack.EMPTY : new ItemStack(item)).toList();
        }
        Gauge(FactoryPanelPosition key, Item item, int stock, int promised, int target,
              boolean satisfied, boolean powered, boolean waiting, List<FactoryPanelPosition> inputs,
              int amount, boolean upTo, int output, List<Integer> inputAmounts, List<BlockPos> links,
              boolean crafting, int unloaded, boolean promisedSatisfied, boolean restocker, boolean missingAddress) {
            this(key, item, stock, promised, target, satisfied, powered, waiting, inputs, amount, upTo, output,
                    inputAmounts, links, crafting, unloaded, promisedSatisfied, restocker, missingAddress, -1, false, null);
        }
        Gauge {
            inputs = List.copyOf(inputs);
            inputAmounts = List.copyOf(inputAmounts);
            links = List.copyOf(links);
            pattern = List.copyOf(pattern);
        }

        CompoundTag display(HolderLookup.Provider registries) {
            var data = new CompoundTag();
            var icon = item == Items.AIR ? ItemStack.EMPTY : new ItemStack(item);
            data.put("Filter", icon.saveOptional(registries));
            data.putInt("FilterAmount", amount);
            data.putBoolean("UpTo", upTo);
            data.putInt("RecipeOutput", output);
            data.putInt("LastLevel", stock);
            data.putInt("LastPromised", promised);
            data.putInt("LastUnloadedLinks", unloaded);
            data.putBoolean("Satisfied", satisfied);
            data.putBoolean("PromisedSatisfied", promisedSatisfied);
            data.putBoolean("RedstonePowered", powered);
            data.putBoolean("Waiting", waiting);
            if (fluid != null) fluid.display(data, stock, promised, unloaded);
            return data;
        }
    }

    // A native update replaces all four slots. Missing slots (including all four) must be deactivated.
    // The client renderer gets public wires separately; never install production connections or recipes.
    void applyTo(FactoryPanelBlockEntity board, HolderLookup.Provider registries) {
        applySlots(board, registries, gauges);
    }

    static void applySlots(FactoryPanelBlockEntity board, HolderLookup.Provider registries, List<Gauge> slots) {
        if (!(board.getLevel() instanceof SchematicLevel level) || !level.isClientSide() || board.isRemoved())
            throw new IllegalArgumentException("Expected a client mirror board");
        var display = new CompoundTag();
        for (Gauge gauge : slots) {
            if (!gauge.key.pos().equals(board.getBlockPos())) continue;
            if (gauge.device != null) continue;
            if (gauge.fluid != null) FluidGauges.prepare(board, gauge.key.slot());
            display.putBoolean("Restocker", gauge.restocker);
            display.put(CreateLang.asId(gauge.key.slot().name()), gauge.display(registries));
        }
        board.handleUpdateTag(display, registries);
        for (Gauge gauge : slots) if (gauge.device != null && gauge.key.pos().equals(board.getBlockPos())) {
            if (!PanelDevices.enabled()) throw new AddonPanels.Unsupported("addon_extra");
            NativeSlots.mirror(board, gauge.key.slot(), gauge.device, registries);
        }
    }

    // Create 6.0.10's public getters can query live networks, and an add-on's write hook may
    // modify the production behaviour. Resolve only these three primitive caches, once. A changed
    // dependency must fail the preview safely, never fall back to serializing a live gauge.
    private static final class Reports {
        static final java.lang.reflect.Field LEVEL = field("lastReportedLevelInStorage");
        static final java.lang.reflect.Field PROMISES = field("lastReportedPromises");
        static final java.lang.reflect.Field UNLOADED = field("lastReportedUnloadedLinks");

        private static java.lang.reflect.Field field(String name) {
            try {
                var field = FactoryPanelBehaviour.class.getDeclaredField(name);
                return field.getType() == int.class && field.trySetAccessible() ? field : null;
            } catch (ReflectiveOperationException | RuntimeException unavailable) { return null; }
        }
        static int read(FactoryPanelBehaviour panel, java.lang.reflect.Field field) {
            if (field == null) throw new IllegalStateException("Unsupported Create gauge cache layout");
            if (panel.getClass() != FactoryPanelBehaviour.class && FluidGauges.fluid(panel))
                return FluidGauges.report(panel, field.getName());
            try { return field.getInt(panel); }
            catch (IllegalAccessException inaccessible) { throw new IllegalStateException(inaccessible); }
        }
    }

    static void promisesCleared(FactoryPanelBehaviour panel, int remaining) {
        // The paused layout won't refresh the cached report until its next native tick.
        if (FluidGauges.fluid(panel)) FluidGauges.promisesCleared(panel, remaining);
        else try { Reports.PROMISES.setInt(panel, remaining); }
        catch (IllegalAccessException inaccessible) { throw new IllegalStateException(inaccessible); }
        if (remaining == 0) panel.promisedSatisfied = false;
    }

    static FactorySnapshot capture(FactoryWorld world, boolean includeBlocks) {
        return capture(world, includeBlocks, includeBlocks);
    }

    static FactorySnapshot devices(FactoryWorld world, boolean withMaterials) {
        return capture(world, false, withMaterials);
    }

    // Published topology is immutable within a content revision. Copy each list only on its first
    // changed entry. A clock-only change reuses the baseline and needs no diff maps or wire data.
    static FactorySnapshot status(FactoryWorld world, FactorySnapshot baseline) {
        List<Cell> cells = baseline.cells;
        for (int i = 0; i < cells.size(); i++) {
            var old = cells.get(i);
            if (!(old.state.getBlock() instanceof RedstoneLinkBlock)) continue;
            var state = world.previewState(old.pos);
            if (state == old.state) continue;
            if (cells == baseline.cells) cells = new ArrayList<>(cells);
            cells.set(i, new Cell(old.pos, state, old.first, old.last));
        }
        List<Gauge> gauges = baseline.gauges;
        for (int i = 0; i < gauges.size(); i++) {
            var old = gauges.get(i);
            var template = world.templateAt(old.key.pos());
            if (template != null) {
                int stored = template.stock(old.key.slot());
                if (stored == old.stock) continue;
                if (gauges == baseline.gauges) gauges = new ArrayList<>(gauges);
                gauges.set(i, template.preview(old.key.slot()));
                continue;
            }
            var panel = world.panelAt(old.key);
            if (panel == null || !panel.isActive()) throw new IllegalStateException("Changed factory graph");
            if (old.device != null) {
                if (!PanelDevices.custom(panel) || NativeSlots.type(panel) != old.device.type()) throw new IllegalStateException("Changed native slot");
                var frame = old.device.type().extended() ? NativeSlots.capture(panel) : old.device.status(NativeSlots.output(panel));
                if (frame.equals(old.device)) continue;
                if (gauges == baseline.gauges) gauges = new ArrayList<>(gauges);
                gauges.set(i, Gauge.nativeGauge(old.key, frame, old.inputs, old.inputAmounts));
                continue;
            }
            int stock = Reports.read(panel, Reports.LEVEL), promises = Reports.read(panel, Reports.PROMISES);
            int unloaded = Reports.read(panel, Reports.UNLOADED);
            boolean missing = panel.isMissingAddress();
            if (stock == old.stock && promises == old.promised && unloaded == old.unloaded && missing == old.missingAddress
                    && panel.satisfied == old.satisfied && panel.redstonePowered == old.powered
                    && panel.waitingForNetwork == old.waiting && panel.promisedSatisfied == old.promisedSatisfied) continue;
            if (gauges == baseline.gauges) gauges = new ArrayList<>(gauges);
            gauges.set(i, new Gauge(old.key, old.item, stock, promises, old.target, panel.satisfied, panel.redstonePowered,
                    panel.waitingForNetwork, old.inputs, old.amount, old.upTo, old.output, old.inputAmounts, old.links,
                     old.crafting, unloaded, panel.promisedSatisfied, old.restocker, missing, old.expiration, old.demand, old.fluid, old.pattern, old.extraWidth));
        }
        if (cells == baseline.cells && gauges == baseline.gauges && world.running() == baseline.running) return baseline;
        return new FactorySnapshot(world.gameTime(), world.running(), cells, gauges, baseline.materials);
    }

    private static FactorySnapshot capture(FactoryWorld world, boolean includeBlocks, boolean withMaterials) {
        if (world == null) return new FactorySnapshot(0, false, List.of(), List.of(), List.of());
        var positions = includeBlocks ? world.positionsView() : world.linkPositions();
        if (positions.size() > (includeBlocks ? FactoryImporter.MAX_BLOCKS : FactoryImporter.MAX_LINKS))
            throw new IllegalArgumentException("Too many factory cells");
        var cells = new ArrayList<Cell>(positions.size());
        for (var pos : positions) {
            var state = world.previewState(pos);
            cells.add(state.getBlock() instanceof RedstoneLinkBlock
                    ? new Cell(pos, state, world.channel(pos, 0).getItem(), world.channel(pos, 1).getItem())
                    : new Cell(pos, state));
        }
        var gauges = new ArrayList<Gauge>();
        for (var board : world.boards()) {
            if (!includeBlocks) cells.add(new Cell(board.getBlockPos(), board.getBlockState()));
            for (var panel : board.panels.values()) {
                if (!panel.isActive()) continue;
                if (gauges.size() >= FactoryImporter.MAX_PANELS || panel.targetedBy.size() > 9
                        || panel.targetedByLinks.size() > FactoryImporter.MAX_LINKS)
                    throw new IllegalArgumentException("Too many factory gauges or connections");
                var inputs = new ArrayList<FactoryPanelPosition>();
                var amounts = new ArrayList<Integer>();
                for (var entry : panel.targetedBy.entrySet()) {
                    var key = entry.getKey();
                    if (!key.equals(entry.getValue().from)) throw new IllegalArgumentException("Inconsistent gauge input");
                    inputs.add(new FactoryPanelPosition(key.pos().immutable(), key.slot()));
                    amounts.add(!PanelDevices.order(panel) ? NativeSignals.token(entry.getValue()) : entry.getValue().amount);
                }
                var links = new ArrayList<BlockPos>();
                for (var entry : panel.targetedByLinks.entrySet()) {
                    if (!entry.getKey().equals(entry.getValue().from.pos()))
                        throw new IllegalArgumentException("Inconsistent gauge link");
                    links.add(entry.getKey().immutable());
                }
                if (PanelDevices.custom(panel)) {
                    gauges.add(Gauge.nativeGauge(panel.getPanelPosition(), NativeSlots.capture(panel), inputs, amounts));
                    continue;
                }
                gauges.add(new Gauge(panel.getPanelPosition(), panel.getFilter().getItem(), Reports.read(panel, Reports.LEVEL),
                        Reports.read(panel, Reports.PROMISES), FactoryLogistics.target(panel), panel.satisfied,
                        panel.redstonePowered, panel.waitingForNetwork, inputs, panel.count, panel.upTo,
                        panel.recipeOutput, amounts, links, !panel.activeCraftingArrangement.isEmpty(),
                        Reports.read(panel, Reports.UNLOADED), panel.promisedSatisfied, board.restocker, panel.isMissingAddress(),
                         panel.promiseClearingInterval, AddonPanels.demand(panel), FluidSettings.capture(panel), Gauge.icons(panel.activeCraftingArrangement),
                         panel.activeCraftingArrangement.size() > 9 ? AddonPanels.width(panel) : 0));
            }
        }
        for (var board : world.templates()) {
            if (!includeBlocks) cells.add(new Cell(board.entity.getBlockPos(), board.entity.getBlockState()));
            board.preview(gauges);
        }
        List<Material> materials = List.of();
        if (withMaterials) {
            try { materials = FactoryMaterials.preview(world); }
            catch (IllegalArgumentException unavailable) { /* Legacy decor may not have a printable item. */ }
        }
        var view = new FactorySnapshot(world.gameTime(), world.running(), cells, gauges, materials);
        // Fail inside the menu's preview error boundary, not later on the connection's encoder thread.
        SnapshotCodec.validate(view, true);
        return view;
    }

    // A logical message inside a bounded PreviewStream transfer. Static terrain travels independently.
    record Update(int menuId, int viewId, boolean full, FactorySnapshot view, long revision, long sequence, boolean gaugeAck)
            implements CustomPacketPayload {
        Update(int menuId, int viewId, boolean full, FactorySnapshot view, long revision, long sequence) {
            this(menuId, viewId, full, view, revision, sequence, false);
        }
        Update(int menuId, int viewId, boolean full, FactorySnapshot view) { this(menuId, viewId, full, view, 0, 1); }
        static final Type<Update> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath(
                FactoryController.MOD_ID, "preview"));
        static final StreamCodec<RegistryFriendlyByteBuf, Update> CODEC = new SnapshotCodec();
        @Override public Type<Update> type() { return TYPE; }

        FactorySnapshot merge(FactorySnapshot previous) {
            return full ? view : previous == null ? null : SnapshotDelta.apply(previous, view);
        }
    }
}
