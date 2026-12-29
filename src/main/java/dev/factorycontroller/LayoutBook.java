package dev.factorycontroller;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;

import com.mojang.logging.LogUtils;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition;
import com.simibubi.create.content.redstone.link.RedstoneLinkBlock;
import com.simibubi.create.content.schematics.SchematicItem;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.NonNullList;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.util.StringUtil;
import net.minecraft.world.ContainerHelper;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.ItemStackHandler;

/** One server-owned layout list per Create frequency. A terminal never owns a row or its contents. */
final class LayoutBook {
    static final int MAX_ENTRIES = 32;
    static final int MAX_NAME = 28;
    private final List<Layout> entries = new ArrayList<>();
    private final Runnable changed;
    private final Level host;
    private final UUID frequency;
    private long revision;
    private long lastImport = Long.MIN_VALUE;
    private boolean settling;

    LayoutBook(Level host, UUID frequency, Runnable changed) {
        this.host = host;
        this.frequency = frequency;
        this.changed = changed;
    }

    UUID frequency() { return frequency; }
    long revision() { return revision; }

    // A single budget covers all same-frequency terminals, including freshly created rows.
    boolean beginImport(long now) {
        if (lastImport != Long.MIN_VALUE && now - lastImport < 40) return false;
        lastImport = now;
        return true;
    }

    private void update() {
        revision++;
        changed.run();
    }

    static final class Layout extends ItemStackHandler {
        private String name = "";
        private long nameVersion;
        private long contentVersion;
        private Runnable changed;
        private FactoryWorld world;

        Layout() { super(1); }
        String name() { return name; }
        long nameVersion() { return nameVersion; }
        long contentVersion() { return contentVersion; }
        FactoryWorld world() { return world; }
        void touch() {
            contentVersion++;
            if (changed != null) changed.run();
        }
        @Override public int getSlotLimit(int slot) { return 1; }
        @Override protected void onContentsChanged(int slot) { touch(); }
    }

    List<Layout> entries() { return List.copyOf(entries); }
    int size() { return entries.size(); }
    boolean full() { return entries.size() >= MAX_ENTRIES; }

    // Reordering a shared list must not exchange the worlds of two rows.
    FactoryWorld world(int index) { return entries.get(index).world; }

    void tickWorlds() {
        for (int i = 0; i < entries.size(); i++) world(i).tick();
    }

    void releaseWorlds() {
        for (Layout layout : entries) release(layout);
    }

    private void release(Layout layout) {
        if (layout.world == null) return;
        layout.world.release();
        layout.world = null;
    }

    // A removed row is not a fresh draft, even if another player still has its editor open.
    boolean available(Layout layout) { return layout.changed == null ? !full() : entries.contains(layout); }

    void keep(Layout layout) {
        if (layout.changed != null || full() || layout.getStackInSlot(0).isEmpty()) return;
        attach(layout);
        changed.run();
    }

    private void attach(Layout layout) {
        if (layout.world == null) layout.world = new FactoryWorld(host, frequency);
        layout.world.publish();
        entries.add(layout);
        layout.changed = this::update;
        revision++;
    }

    void adopt(LayoutBook staged) {
        if (this == staged || !frequency.equals(staged.frequency) || host != staged.host)
            throw new IllegalArgumentException("Cannot merge different factory accounts");
        for (Layout layout : staged.entries) attach(layout);
        staged.entries.clear();
    }

    // The caller hands over a staged world, including on failure. Never price the discarded blueprint NBT.
    String install(Layout row, FactoryWorld staged, Supplier<Collection<IItemHandler>> source) {
        return install(row, staged, source, null);
    }

    String install(Layout row, FactoryWorld staged, Supplier<Collection<IItemHandler>> source, FactoryMaterials.Scan pricing) {
        if (staged.published() || staged.running() || !staged.materials.empty()) throw new IllegalArgumentException("Not a new import");
        return exchange(row, staged, null, null, ItemStack.EMPTY, source, pricing);
    }

    String editGauge(Layout row, GaugeAction action, ItemStack sample, IItemHandler inventory, HolderLookup.Provider registries) {
        return editGauge(row, action, sample, inventory, registries, null);
    }

    String editGauge(Layout row, GaugeAction action, ItemStack sample, IItemHandler inventory, HolderLookup.Provider registries,
                     net.minecraft.server.level.ServerPlayer actor) {
        if (row == null || row.world == null) return "changed";
        var session = new PanelSession(action.menuId(), action.viewId(), row.contentVersion, row.world, row.world.geometryVersion());
        var commit = PanelCommit.bind(session, row, action);
        return commit == null ? "changed" : commit.submit(this, row, sample, inventory, registries, actor);
    }

    String editGauge(Layout row, GaugeAction action, ItemStack sample, IItemHandler inventory, HolderLookup.Provider registries,
                     net.minecraft.server.level.ServerPlayer actor, PanelCommit commit) {
        ItemStack payment = ItemStack.EMPTY;
        if (action.kind() == GaugeAction.Kind.ADD_SLOT && row.world != null) {
            var item = row.world.getBlockState(action.target().pos()).getBlock().asItem();
            for (int i = 0; i < inventory.getSlots(); i++) {
                var stack = inventory.getStackInSlot(i);
                if (stack.is(item) && BuildSelection.selectable(stack)) { payment = stack; break; }
            }
        }
        return editGauge(row, action, sample, payment, inventory, registries, actor, commit);
    }

    private String editGauge(Layout row, GaugeAction action, ItemStack sample, ItemStack payment,
                             IItemHandler inventory, HolderLookup.Provider registries, net.minecraft.server.level.ServerPlayer actor,
                             PanelCommit commit) {
        if (settling || !entries.contains(row) || row.world == null || row.world.running() || row.world.isClosed()
                || !row.world.published() || row.contentVersion != action.revision()) return "changed";
        var original = row.world;
        if (action.kind() == GaugeAction.Kind.NATIVE && !PanelDevices.accepts(original, action)) return "changed";
        FactoryWorld copy = null;
        settling = true; // add-on callbacks must not recursively install a second edit during copy/apply
        try {
            copy = original.copyForEdit(registries);
            if (commit != null && !commit.permits(row, action, copy, true)) return "changed";
            String error = GaugeEditor.apply(copy, action, action.kind() == GaugeAction.Kind.ADD_SLOT ? payment : sample, registries, actor);
            if (!error.isEmpty()) return error;
            if (row.world != original || row.contentVersion != action.revision() || original.isClosed() || original.running()
                    || commit != null && !commit.permits(row, action, copy, false)) return "changed";
            var staged = copy;
            copy = null;
            settling = false;
            return backpackResult(exchange(row, staged, null, action, payment, () -> List.of(inventory), null));
        } finally {
            settling = false;
            if (copy != null) copy.release();
        }
    }

    String build(Layout row, LayoutAction.BlockEdit edit, Inventory player, HolderLookup.Provider registries) {
        var world = row.world;
        if (world == null || edit.revision() != row.contentVersion || world.running()) return "changed";
        boolean placing = edit.tool() == LayoutAction.Tool.PLACE;
        boolean removing = edit.tool() == LayoutAction.Tool.REMOVE;
        BlockPos pos = edit.anchor();
        var anchor = world.getBlockState(pos);
        if (world.hasBlocks() ? anchor.isAir() : !placing || !pos.equals(BlockPos.ZERO)) return "changed";
        var state = removing ? Blocks.AIR.defaultBlockState() : BuildSelection.resolve(player, edit.slot(), edit.expected());
        if (state == null) return "select_block";
        var inventory = MaterialExchange.backpack(player);
        var payment = state.getBlock() instanceof FactoryPanelBlock ? player.getItem(edit.slot()) : ItemStack.EMPTY;
        if (anchor.getBlock() instanceof FactoryPanelBlock && (removing || placing && state.is(anchor.getBlock()))) {
            var slot = FactoryPanelBlock.getTargetedSlot(pos, anchor, edit.location());
            var target = new FactoryPanelPosition(pos, slot);
            if (removing != (world.panelAt(target) != null)) return removing ? "slot_empty" : "slot_occupied";
            var kind = removing ? GaugeAction.Kind.REMOVE_SLOT : GaugeAction.Kind.ADD_SLOT;
            var action = new GaugeAction(edit.menuId(), edit.viewId(), edit.revision(), kind, target, target, 0, -1, "");
            // Block-tool slot purchases already carry the validated hotbar payment; no page transaction.
            return editGauge(row, action, ItemStack.EMPTY, payment, inventory, registries, null, null);
        }
        if (placing && !anchor.isAir()) pos = pos.relative(edit.face());
        var previous = world.getBlockState(pos);
        if (placing != previous.isAir()) return "changed";
        if (!BuildSelection.singleCell(previous)) return "unsupported_material";
        if (!payment.isEmpty() && placing && !anchor.isAir()) state = BuildSelection.mount(state, edit.face());
        return editBlock(row, pos, state, inventory, registries, edit, payment);
    }

    String editBlock(Layout row, BlockPos pos, BlockState state, IItemHandler inventory, HolderLookup.Provider registries) {
        return editBlock(row, pos, state, inventory, registries, null, ItemStack.EMPTY);
    }

    private String editBlock(Layout row, BlockPos pos, BlockState state, IItemHandler inventory,
                             HolderLookup.Provider registries, LayoutAction.BlockEdit hit, ItemStack payment) {
        if (settling || !entries.contains(row) || row.world.running() || state.is(Blocks.STRUCTURE_VOID)) return "changed";
        var old = row.world;
        // Don't turn a configuration change into a full-board purchase on legacy layouts.
        if (Templates.block(state)) return "unsupported_material"; // No unconfigured, unpriced template shells.
        if (old.getBlockState(pos).getBlock() == state.getBlock()
                && (state.getBlock() instanceof FactoryPanelBlock || state.getBlock() instanceof RedstoneLinkBlock))
            return "gauge_same";
        if (old.getBlockState(pos) == state) return "changed";
        if (PanelDevices.contains(old.boardAt(pos))) return "addon_extra"; // no bulk removal until receipt and signal teardown are both audited
        if ((old.boardAt(pos) != null || old.templateAt(pos) != null) && GaugeEditor.usedInCraft(old, pos, null)) return "gauge_craft";
        if ((hit == null || payment.isEmpty() || hit.tool() != LayoutAction.Tool.PLACE) && state == state.getBlock().defaultBlockState()
                && (state.getBlock() instanceof RedstoneLinkBlock || state.getBlock() instanceof FactoryPanelBlock))
            state = GaugeEditor.orientPlacement(old, pos, state);
        if (!state.isAir() && old.getBlockState(pos).isAir()) {
            if (old.positionsView().size() >= FactoryLimits.blocks() || !old.fits(pos)) return "limit";
        }
        // Disconnection can touch other boards. Stage the entire graph rather than try to reconstruct it on failure.
        FactoryWorld copy = old.copyForEdit(registries);
        boolean handedOff = false;
        try {
            copy.materials.forget(pos);
            if (!copy.setBlock(pos, state)) return "unsupported_material";
            if (state.getBlock() instanceof FactoryPanelBlock && copy.boardAt(pos).activePanels() == 0) {
                var slot = hit == null || !old.hasBlocks() ? FactoryPanelBlock.PanelSlot.TOP_LEFT
                        : FactoryPanelBlock.getTargetedSlot(pos, state, hit.location());
                if (!PanelDevices.add(copy, copy.boardAt(pos), slot, payment)) return "invalid";
            }
            if (state.getBlock() instanceof RedstoneLinkBlock && copy.linkPositions().size() > FactoryLimits.links()
                    || state.getBlock() instanceof FactoryPanelBlock && (copy.boards().size() > FactoryImporter.MAX_PANELS
                    || copy.activePanels() > FactoryLimits.panels())) return "limit";
            handedOff = true;
            return backpackResult(exchange(row, copy, pos, null, payment, () -> List.of(inventory), null));
        } finally { if (!handedOff) copy.release(); }
    }

    private static String backpackResult(String status) {
        return switch (status) {
            case "missing_materials" -> "player_missing";
            case "no_space" -> "player_full";
            default -> status;
        };
    }

    private String exchange(Layout row, FactoryWorld staged, BlockPos only, GaugeAction edit, ItemStack payment,
                            Supplier<Collection<IItemHandler>> source, FactoryMaterials.Scan pricing) {
        boolean installed = false;
        try {
            if (settling || !entries.contains(row) || row.world.running() || !frequency.equals(staged.frequency())) return "changed";
            settling = true;
            try {
                var old = row.world;
                // The server policy may have changed while the quotation was on screen. Never
                // apply the new, lower admission limits to loading, editing down or refunding old saves.
                if (only == null && edit == null && (staged.positionsView().size() > FactoryLimits.blocks()
                        || staged.linkPositions().size() > FactoryLimits.links()
                        || staged.boards().size() > FactoryImporter.MAX_PANELS
                        || staged.boards().stream().mapToInt(b -> b.activePanels()).sum() > FactoryLimits.panels())) return "limit";
                String wiring = GaugeEditor.reindex(staged);
                if (!wiring.isEmpty()) return wiring;
                if (!AddonPanels.canPublish(staged)) return "addon_unavailable";
                Map<FactoryMaterials.Key, Long> delta;
                if (edit == null) {
                    // Reuse only a complete server-side bill for this exact immutable draft. Still
                    // recalculate the difference and settle against the live adjacent inventories.
                    var bill = pricing == null ? staged.price(only) : pricing.bill(staged);
                    if (!payment.isEmpty()) {
                        if (staged.boardAt(only) == null || staged.boardAt(only).activePanels() != 1) return "invalid";
                        bill.costs().put(only, MaterialLedger.Receipt.of(Map.of(FactoryMaterials.Key.receipt(payment), 1), 0));
                    }
                    if (only != null && !staged.getBlockState(only).isAir() && bill.costs().isEmpty()) return "unsupported_material";
                    delta = old.materials.difference(bill, only);
                    staged.materials.record(bill);
                } else {
                    if (edit.revision() != row.contentVersion) return "changed";
                    delta = switch (edit.kind()) {
                        case ADD_SLOT, REMOVE_SLOT -> FactoryMaterials.changeSlot(old, staged, edit.target(), payment);
                        default -> Map.of(); // Configuration never purchases the layout again.
                    };
                }
                // Only the inventory transaction needs the selected tuning, never the receipt or quote.
                if (BuildSelection.tunedGauge(payment) && delta.getOrDefault(FactoryMaterials.Key.receipt(payment), 0L) > 0) {
                    delta = new java.util.LinkedHashMap<>(delta);
                    delta.put(new FactoryMaterials.Key(payment), delta.remove(FactoryMaterials.Key.receipt(payment)));
                }
                if (!delta.isEmpty()) {
                    String failure = MaterialExchange.settle(delta, source);
                    if (!failure.isEmpty()) return failure;
                }
                staged.publish();
                row.world = staged;
                installed = true;
                row.touch();
                old.release();
                return "";
            } finally { settling = false; }
        } catch (RuntimeException error) {
            LogUtils.getLogger().error("Factory material exchange failed", error);
            return installed ? "" : "unsupported_material";
        } finally { if (!installed) staged.release(); }
    }

    void rename(Layout layout, String name) {
        if (!entries.contains(layout)) return;
        String cleaned = cleanName(name);
        if (layout.name.equals(cleaned)) return;
        layout.name = cleaned;
        layout.nameVersion++;
        update();
    }

    private static String cleanName(String name) {
        String safe = StringUtil.filterText(name).strip();
        return safe.length() <= MAX_NAME ? safe : safe.substring(0, MAX_NAME);
    }

    void move(Layout layout, int target) {
        if (target >= 0 && target < entries.size() && entries.remove(layout)) {
            entries.add(target, layout);
            update();
        }
    }

    String remove(Layout layout, Supplier<Collection<IItemHandler>> target, Consumer<ItemStack> refund) {
        if (settling || !entries.contains(layout)) return "changed";
        settling = true;
        try {
            var paid = layout.world.materials;
            if (!paid.empty()) {
                String failure = MaterialExchange.settle(paid.difference(null, null), target);
                if (!failure.isEmpty()) return failure;
            }
            entries.remove(layout);
            release(layout);
            ItemStack paper = layout.extractItem(0, 1, false);
            if (!paper.isEmpty()) refund.accept(paper);
            update();
            return "";
        } finally { settling = false; }
    }

    void write(CompoundTag tag, HolderLookup.Provider registries) {
        ListTag list = new ListTag();
        for (Layout layout : entries) {
            CompoundTag entry = new CompoundTag();
            entry.putString("Name", layout.name);
            entry.put("World", layout.world.save(registries));
            ItemStack paper = layout.getStackInSlot(0);
            if (!paper.isEmpty()) entry.put("Item", paper.save(registries));
            list.add(entry);
        }
        tag.put("FactoryLayouts", list);
    }

    void append(CompoundTag tag, HolderLookup.Provider registries, boolean legacy) {
        if (legacy && !tag.contains("FactoryLayouts")) {
            readLegacy(tag, registries);
            return;
        }
        if (!(tag.get("FactoryLayouts") instanceof ListTag rows) || (!rows.isEmpty() && rows.getElementType() != Tag.TAG_COMPOUND)
                || (legacy && (tag.contains("FactoryLayout") || tag.contains("Items"))))
            throw new IllegalArgumentException("Invalid factory layout list");
        // A merge from several old terminals can exceed the new-entry cap. Never truncate existing rows.
        for (Tag value : rows) {
            CompoundTag entry = (CompoundTag) value;
            Layout layout = new Layout();
            if (!entry.contains("Name", Tag.TAG_STRING) || !legacy && !entry.contains("World", Tag.TAG_COMPOUND))
                throw new IllegalArgumentException("Missing factory layout data");
            layout.name = cleanName(entry.getString("Name"));
            if (entry.contains("Item")) loadPaper(layout, ItemStack.parseOptional(registries, entry.getCompound("Item")));
            if (!legacy) layout.world = new FactoryWorld(host, frequency, entry.getCompound("World"), registries);
            attach(layout);
        }
    }

    // In 0.1.0 only Items[0] represented a real item. The other tag only indicates a saved row.
    private void readLegacy(CompoundTag tag, HolderLookup.Provider registries) {
        if (tag.contains("FactoryLayout") && !tag.contains("FactoryLayout", Tag.TAG_COMPOUND))
            throw new IllegalArgumentException("Invalid legacy layout marker");
        if (tag.contains("Items") && (!(tag.get("Items") instanceof ListTag list) || list.size() > 1
                || !list.isEmpty() && (list.getElementType() != Tag.TAG_COMPOUND
                || !list.getCompound(0).contains("Slot", Tag.TAG_BYTE) || list.getCompound(0).getByte("Slot") != 0)))
            throw new IllegalArgumentException("Invalid legacy inventory");
        NonNullList<ItemStack> papers = NonNullList.withSize(1, ItemStack.EMPTY);
        ContainerHelper.loadAllItems(tag, papers, registries);
        Layout old = new Layout();
        if (!tag.getList("Items", Tag.TAG_COMPOUND).isEmpty()) loadPaper(old, papers.getFirst());
        if (!old.getStackInSlot(0).isEmpty() || !tag.getCompound("FactoryLayout").isEmpty()) attach(old);
    }

    private static void loadPaper(Layout layout, ItemStack stack) {
        if (!(stack.getItem() instanceof SchematicItem) || stack.getCount() != 1)
            throw new IllegalArgumentException("Unreadable schematic inventory; not replacing it with an empty slot");
        layout.setStackInSlot(0, stack);
    }
}
