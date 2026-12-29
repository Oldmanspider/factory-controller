package dev.factorycontroller;

import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.simibubi.create.api.schematic.requirement.SchematicRequirementRegistries;
import com.simibubi.create.api.schematic.requirement.SpecialBlockItemRequirement;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlockEntity;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock.PanelSlot;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition;
import com.simibubi.create.content.schematics.cannon.MaterialChecklist;
import com.simibubi.create.content.schematics.requirement.ItemRequirement;
import com.simibubi.create.content.schematics.requirement.ItemRequirement.ItemUseType;
import com.simibubi.create.foundation.utility.CreateLang;
import dev.factorycontroller.MaterialLedger.Receipt;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.piston.PistonHeadBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;

/** Native schematic requirements, with local receipts for reversible layout edits. */
final class FactoryMaterials {
    record Bill(MaterialLedger costs, BlockPos only) {
        // Create's convenience API is int-only. Never narrow the real bill or use it for settlement.
        MaterialChecklist checklist() {
            var list = new MaterialChecklist();
            costs.totals().forEach((item, n) -> list.required.put(item, Math.toIntExact(n)));
            return list;
        }
    }

    private MaterialLedger paid = new MaterialLedger();
    // True for a full purchase and its paid edits. Do not infer this from disk presence:
    // a legacy world may have missing/partial receipts, or the mod's requirements may have changed.
    private boolean fullyPriced;
    private BlockPos editing;
    private List<FactorySnapshot.Material> summary;
    private long rules = VirtualTickers.rulesVersion();
    private Scan pending;

    private void refreshRules() {
        if (rules == VirtualTickers.rulesVersion()) return;
        rules = VirtualTickers.rulesVersion();
        fullyPriced = false;
        summary = null;
    }

    // One lease per open preview; no staged import or viewer can supply a bill for another world.
    Scan request(FactoryWorld world, FactoryWork work) {
        refreshRules();
        if (!world.published() || world.materials != this) throw new IllegalArgumentException();
        if (summary != null || fullyPriced && editing == null) return null;
        if (pending == null || !pending.current(world)) {
            pending = world.scan(true);
            work.submit(pending);
        }
        pending.readers++;
        return pending;
    }

    static final class Scan extends FactoryWork.Job {
        private final FactoryWorld world;
        private final FactoryLevel level;
        private final long geometry, rules = VirtualTickers.rulesVersion();
        private final int total;
        private final java.util.Iterator<BlockPos> positions;
        private final IdentityHashMap<BlockState, Receipt> byState = new IdentityHashMap<>();
        private final MaterialLedger costs;
        private final IdentityHashMap<Receipt, int[]> counts;
        private int processed, readers, priced;
        private boolean same = true;
        private Receipt lastPaid, lastRequired;

        Scan(FactoryWorld world, FactoryLevel level, boolean verify) {
            this.world = world;
            this.level = level;
            geometry = world.geometryVersion();
            var cells = world.positionsView();
            total = cells.size();
            positions = cells.iterator();
            costs = verify ? null : new MaterialLedger();
            counts = verify ? new IdentityHashMap<>() : null;
        }

        boolean current(FactoryWorld expected) {
            return world == expected && !world.isClosed() && rules == VirtualTickers.rulesVersion()
                    && geometry == world.geometryVersion();
        }
        void detach() {
            if (--readers == 0) {
                if (world.materials.pending == this) world.materials.pending = null;
                close();
            }
        }
        @Override int percent() { return done ? 100 : Math.min(99, processed * 100 / Math.max(1, total)); }
        @Override boolean step() {
            if (!current(world)) { error = "changed"; return true; }
            var materials = world.materials;
            for (int n = 0; n < FactoryWork.BATCH && positions.hasNext(); n++) {
                var pos = positions.next();
                var receipt = requirement(level, pos, byState);
                processed++;
                if (costs != null) {
                    if (receipt != null) costs.put(pos, receipt);
                    continue;
                }
                // For a preview count requirements, don't allocate another dense ledger. Compare
                // exact receipts at each occupied position AND count extras outside the layout.
                if (receipt != null) { counts.computeIfAbsent(receipt, key -> new int[1])[0]++; priced++; }
                if (same) {
                    var old = materials.paid.get(pos);
                    if (old != lastPaid || receipt != lastRequired) {
                        same = java.util.Objects.equals(old, receipt);
                        lastPaid = old;
                        lastRequired = receipt;
                    }
                }
            }
            if (positions.hasNext()) return false;
            if (costs == null && materials.pending == this && current(world)) {
                var required = new LinkedHashMap<Item, Long>();
                counts.forEach((receipt, count) -> receipt.parts().forEach(part ->
                        required.merge(part.key().stack().getItem(), (long) count[0] * part.count(), Math::addExact)));
                materials.summary = lines(required, materials.paid.totals());
                materials.fullyPriced = same && priced == materials.paid.size();
                materials.editing = null;
                materials.pending = null;
            }
            return true;
        }
        Bill bill(FactoryWorld expected) {
            if (!done || !error.isEmpty() || costs == null || processed != total || !current(expected))
                throw new IllegalStateException("Incomplete or stale import");
            return new Bill(costs, null);
        }
    }

    static Bill price(FactoryLevel level, Iterable<BlockPos> positions, BlockPos only) {
        var costs = new MaterialLedger();
        var byState = new IdentityHashMap<BlockState, Receipt>();
        for (var pos : positions) {
            var receipt = requirement(level, pos, byState);
            if (receipt != null) costs.put(pos, receipt);
        }
        return new Bill(costs, only);
    }

    private static Receipt requirement(FactoryLevel level, BlockPos pos, IdentityHashMap<BlockState, Receipt> byState) {
        var state = level.getBlockState(pos);
        if (SectionCells.device(state)) return price(level, pos, state);
        // All static requirements receive (state, null). Never instantiate an inventory to price its shell.
        var receipt = byState.get(state);
        if (receipt == null && !byState.containsKey(state)) {
            receipt = price(level, pos, state);
            byState.put(state, receipt);
        }
        return receipt;
    }

    private static Receipt price(FactoryLevel level, BlockPos pos, BlockState state) {
        // Secondary parts ignored by SchematicannonBlockEntity.shouldIgnoreBlockState.
        if (state.isAir() || state.getBlock() instanceof PistonHeadBlock
                || state.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF)
                && state.getValue(BlockStateProperties.DOUBLE_BLOCK_HALF) == DoubleBlockHalf.UPPER
                || state.hasProperty(BlockStateProperties.BED_PART)
                && state.getValue(BlockStateProperties.BED_PART) == BedPart.HEAD) return null;
        var entity = SectionCells.device(state) ? level.getBlockEntity(pos) : null;
        // Let the cannon aggregate active behaviours, including Improve's template slots.
        var requirement = ItemRequirement.of(state, entity);
        if (requirement.isInvalid()) {
            // New imports skip these cells. Retain old layouts without inventing refundable costs.
            var block = state.getBlock();
            if (!SectionCells.device(state) && block.asItem() == Items.AIR
                    && !(block instanceof SpecialBlockItemRequirement)
                    && SchematicRequirementRegistries.BLOCKS.get(block) == null) return null;
            throw new IllegalArgumentException("No schematic material at " + pos);
        }
        int slots = entity instanceof FactoryPanelBlockEntity board ? board.activePanels()
                : Templates.entity(entity) ? Integer.bitCount(level.templates.get(pos).mask()) : 0;
        if (slots == 0 && requirement.isEmpty()) return null;
        var counts = new LinkedHashMap<Key, Integer>();
        int parts = 0;
        for (var part : requirement.getRequiredItems()) {
            if (part.usage != ItemUseType.CONSUME || part.stack.isEmpty() || !part.matches(part.stack)
                    || part.stack.getCount() > MaterialLedger.MAX_STACK || ++parts > MaterialLedger.MAX_PARTS)
                throw new IllegalArgumentException("Unsupported schematic material at " + pos);
            counts.merge(Key.receipt(part.stack), part.stack.getCount(), Math::addExact);
        }
        if (slots > 0 && counts.values().stream().mapToInt(Integer::intValue).sum() != slots)
            throw new IllegalArgumentException("Incomplete gauge requirements");
        // EG's requirement counts both ends, but only the cable owner drops an item.
        if (entity instanceof FactoryPanelBlockEntity board && board.panels.values().stream().anyMatch(PanelDevices::twin)) {
            var units = new java.util.TreeMap<Integer, Key>();
            int mask = 0;
            for (var p : board.panels.values()) if (p.isActive() && !PanelDevices.twin(p)) {
                var partsForSlot = p.getRequiredItems().getRequiredItems();
                if (partsForSlot.size() != 1) throw new IllegalArgumentException("Ambiguous panel material");
                int bit = 1 << p.slot.ordinal();
                mask |= bit;
                units.put(bit, Key.receipt(partsForSlot.getFirst().stack));
            }
            return units.isEmpty() ? null : Receipt.panels(units, mask);
        }
        // The cannon's aggregate has no slot order. Only heterogeneous boards need ordered receipts.
        if (entity instanceof FactoryPanelBlockEntity board && counts.size() > 1) {
            var units = new java.util.TreeMap<Integer, Key>();
            int mask = 0;
            for (var panel : board.panels.values()) if (panel.isActive()) {
                var partsForSlot = panel.getRequiredItems().getRequiredItems();
                if (partsForSlot.size() != 1) throw new IllegalArgumentException("Ambiguous panel material");
                var unit = Key.receipt(partsForSlot.getFirst().stack);
                if (counts.merge(unit, -1, Integer::sum) < 0) throw new IllegalArgumentException("Inconsistent panel material");
                int bit = 1 << panel.slot.ordinal();
                mask |= bit;
                units.put(bit, unit);
            }
            return Receipt.panels(units, mask);
        }
        // A derived board may inherit the parent's normal gauge requirement. Keep its own item.
        if (slots > 0 && entity instanceof FactoryPanelBlockEntity board && state.getBlock().asItem() instanceof BlockItem item
                && item.getBlock() == state.getBlock() && !counts.keySet().iterator().next().stack().is(item)
                && board.panels.values().stream().noneMatch(p -> p.isActive() && (FluidGauges.fluid(p) || PanelDevices.custom(p))))
            return Receipt.of(Map.of(new Key(new ItemStack(item)), slots), 0);
        return counts.isEmpty() ? null : Receipt.of(counts, 0);
    }

    boolean contains(BlockPos pos) { return paid.get(pos) != null; }
    boolean empty() { return paid.isEmpty(); }
    int receiptCount() { return paid.size(); }
    void forget(BlockPos pos) {
        paid.put(pos, null);
        if (editing != null && !editing.equals(pos)) fullyPriced = false;
        editing = pos.immutable();
        summary = null;
    }
    void record(Bill bill) {
        if (bill.only == null) {
            paid = bill.costs.copy();
            fullyPriced = true;
        } else {
            if (editing != null && !editing.equals(bill.only)) fullyPriced = false;
            paid.put(bill.only, bill.costs.get(bill.only));
        }
        editing = null;
        summary = null;
    }

    void copyFrom(FactoryMaterials original) {
        original.refreshRules();
        paid = original.paid.copy();
        fullyPriced = original.fullyPriced;
        editing = original.editing;
        summary = original.summary;
    }

    static int activeSlots(FactoryWorld world, BlockPos pos) {
        if (world.templateAt(pos) != null) return world.templateAt(pos).mask();
        var board = world.boardAt(pos);
        int slots = 0;
        if (board != null) for (var panel : board.panels.values())
            if (panel.isActive() && !PanelDevices.twin(panel)) slots |= 1 << panel.slot.ordinal();
        return slots;
    }

    // Move only paid units. A legacy unpaid slot stays unpaid.
    void relocate(FactoryPanelPosition from, FactoryPanelPosition to, int before, int dest) {
        int a = 1 << from.slot().ordinal(), b = 1 << to.slot().ordinal();
        boolean same = from.pos().equals(to.pos());
        var left = paid.get(from.pos());
        var right = paid.get(to.pos());
        var src = left == null ? new java.util.TreeMap<Integer, Key>() : left.panels(before);
        var dst = same ? src : right == null ? new java.util.TreeMap<Integer, Key>() : right.panels(dest);
        var key = src.remove(a);
        if (key != null) dst.put(b, key);
        if (!same) paid.put(from.pos(), src.isEmpty() ? null : Receipt.panels(src, before & ~a));
        int active = (same ? before & ~a : dest) | b;
        paid.put(to.pos(), dst.isEmpty() ? null : Receipt.panels(dst, active));
        summary = null;
    }

    static Map<Key, Long> changeSlot(FactoryWorld old, FactoryWorld staged, FactoryPanelPosition slot, ItemStack selected) {
        var prior = old.panelAt(slot);
        if (PanelDevices.twin(prior)) slot = NativeCorners.pair(prior);
        BlockPos pos = slot.pos().immutable();
        int before = activeSlots(old, pos), after = activeSlots(staged, pos);
        int bit = 1 << slot.slot().ordinal();
        if ((before ^ after) != bit) throw new IllegalArgumentException("Not a single-slot edit");
        var previous = old.materials.paid.get(pos);
        var units = previous == null ? new java.util.TreeMap<Integer, Key>() : previous.panels(before);
        boolean adding = (after & bit) != 0;
        Key key;
        if (adding) {
            key = selected.isEmpty() ? staged.price(pos).costs.get(pos).panels(after).get(bit) : Key.receipt(selected);
            units.put(bit, key);
        } else key = units.remove(bit);
        var next = staged.materials;
        next.forget(pos);
        next.fullyPriced &= units.size() == Integer.bitCount(after);
        next.editing = null;
        if (!units.isEmpty()) next.paid.put(pos, Receipt.panels(units, after));
        return key == null ? Map.of() : Map.of(key, adding ? 1L : -1L);
    }

    static List<FactorySnapshot.Material> preview(FactoryWorld world) {
        var materials = world.materials;
        materials.refreshRules();
        if (world.published() && materials.summary != null) return materials.summary;
        var gathered = materials.paid.totals();
        var required = gathered;
        if (!world.published() || !materials.fullyPriced || materials.editing != null) {
            var quoted = world.price(null).costs;
            required = quoted.totals();
            if (world.published()) {
                materials.fullyPriced = materials.paid.matches(quoted);
                materials.editing = null;
            }
        }
        var lines = lines(required, gathered);
        if (world.published()) materials.summary = lines;
        return lines;
    }

    private static List<FactorySnapshot.Material> lines(Map<Item,Long> required, Map<Item,Long> gathered) {
        if (required.size() > MaterialPlan.MAX_LINES) throw new IllegalArgumentException("Too many material rows");
        return required.entrySet().stream().map(entry -> new FactorySnapshot.Material(entry.getKey(),
                entry.getValue(), gathered.getOrDefault(entry.getKey(), 0L)))
                .sorted(Comparator.comparingLong(FactorySnapshot.Material::required).reversed()
                        .thenComparingInt(line -> Item.getId(line.item()))).toList();
    }

    // Never use ItemStack itself as a map key: counts are aggregated, components must match.
    record Key(ItemStack stack) {
        Key { stack = stack.copyWithCount(1); }
        static Key receipt(ItemStack stack) {
            return new Key(BuildSelection.tunedGauge(stack) ? new ItemStack(stack.getItem()) : stack);
        }
        @Override public int hashCode() { return ItemStack.hashItemAndComponents(stack); }
        @Override public boolean equals(Object other) {
            return other instanceof Key key && ItemStack.isSameItemSameComponents(stack, key.stack);
        }
    }

    /** Positive quantities are purchases, negatives go back to the selected inventory. */
    Map<Key, Long> difference(Bill next, BlockPos only) {
        var result = new LinkedHashMap<Key, Long>();
        if (next != null) next.costs.addTo(result, null, 1);
        paid.addTo(result, only, -1);
        result.values().removeIf(n -> n == 0);
        return result;
    }

    void save(CompoundTag saved, HolderLookup.Provider registries) { paid.save(saved, registries); }
    void load(CompoundTag saved, FactoryWorld world, HolderLookup.Provider registries) { paid.load(saved, world, registries); }

    // Small worlds retain the old per-cell disk schema. The importer never reads either kind of receipt.
    void save(BlockPos pos, CompoundTag cell, HolderLookup.Provider registries) {
        var receipt = paid.get(pos);
        if (receipt != null) receipt.save(cell, registries);
    }

    void load(BlockPos pos, CompoundTag cell, HolderLookup.Provider registries) {
        if (!cell.contains("PaidMaterials") && !cell.contains("PaidGaugeSlots")) return;
        var receipt = Receipt.read(cell, registries);
        if (receipt.slots() != 0) {
            int active = 0;
            var board = cell.getCompound(cell.contains("Template", Tag.TAG_COMPOUND) ? "Template" : "Board");
            for (var slot : PanelSlot.values()) if (board.contains(CreateLang.asId(slot.name()), Tag.TAG_COMPOUND)
                    || !cell.contains("Template") && PanelDevices.savedSlot(board, slot))
                active |= 1 << slot.ordinal();
            if ((receipt.slots() & active) != receipt.slots()) throw new IllegalArgumentException("Invalid paid gauge slots");
        }
        paid.put(pos, receipt);
    }
}
