package dev.factorycontroller;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import dev.factorycontroller.FactoryMaterials.Key;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

/** Exact receipts. Positions share immutable entries; a staged edit clones only the touched 16³ page. */
final class MaterialLedger {
    private static final int PAGE = 4096;
    static final int MAX_PARTS = 64, MAX_STACK = 99;

    record Part(Key key, int count) {}
    record Receipt(List<Part> parts, int slots) {
        // Uniform receipts use the legacy compact form. Mixed panels keep one part per paid
        // slot in ascending ordinal order so item and fluid gauges refund the right item.
        static Receipt panels(java.util.SortedMap<Integer, Key> units, int active) {
            int mask = 0;
            for (int bit : units.keySet()) mask |= bit;
            var first = units.values().iterator().next();
            if (units.values().stream().allMatch(first::equals))
                return of(Map.of(first, units.size()), mask == active ? 0 : mask);
            return new Receipt(units.values().stream().map(k -> new Part(k, 1)).toList(), mask);
        }

        java.util.SortedMap<Integer, Key> panels(int active) {
            int mask = slots == 0 ? active : slots;
            if (mask == 0 || (mask & ~15) != 0 || (mask & active) != mask)
                throw new IllegalArgumentException("Invalid panel receipt mask");
            var units = new java.util.TreeMap<Integer, Key>();
            for (var part : parts) for (int i = 0; i < part.count; i++) {
                if (mask == 0) throw new IllegalArgumentException("Excess gauge material");
                units.put(Integer.lowestOneBit(mask), part.key);
                mask &= mask - 1;
            }
            if (mask != 0) throw new IllegalArgumentException("Incomplete gauge receipt");
            return units;
        }

        // Coalesce duplicate component variants, even when their combined count won't fit a stack.
        static Receipt of(Map<Key, Integer> counts, int slots) {
            return new Receipt(counts.entrySet().stream().map(e -> new Part(e.getKey(), e.getValue())).toList(), slots);
        }

        void save(CompoundTag tag, HolderLookup.Provider registries) {
            var list = new ListTag();
            for (var part : parts) for (int left = part.count; left > 0; left -= MAX_STACK)
                list.add(part.key.stack().copyWithCount(Math.min(left, MAX_STACK)).save(registries));
            tag.put("PaidMaterials", list);
            if (slots != 0) tag.putInt("PaidGaugeSlots", slots);
        }

        static Receipt read(CompoundTag tag, HolderLookup.Provider registries) {
            if (!(tag.get("PaidMaterials") instanceof ListTag list) || list.isEmpty() || list.size() > MAX_PARTS
                    || list.getElementType() != Tag.TAG_COMPOUND) throw new IllegalArgumentException("Invalid receipt");
            int mask = tag.getInt("PaidGaugeSlots");
            if (tag.contains("PaidGaugeSlots") && (!tag.contains("PaidGaugeSlots", Tag.TAG_INT) || mask == 0))
                throw new IllegalArgumentException("Invalid gauge receipt");
            var counts = new LinkedHashMap<Key, Integer>();
            var ordered = new java.util.ArrayList<Part>();
            var ops = registries.createSerializationContext(NbtOps.INSTANCE);
            for (Tag value : list) {
                var data = (CompoundTag) value;
                var stack = ItemStack.CODEC.parse(ops, data).getOrThrow(IllegalArgumentException::new);
                if (stack.isEmpty() || stack.getCount() > MAX_STACK || !data.contains("count", Tag.TAG_INT)
                        || data.getInt("count") != stack.getCount()) throw new IllegalArgumentException("Invalid paid material");
                if (mask == 0) counts.merge(Key.receipt(stack), stack.getCount(), Math::addExact);
                else ordered.add(new Part(Key.receipt(stack), stack.getCount()));
            }
            if (mask == 0) return of(counts, 0);
            var receipt = new Receipt(List.copyOf(ordered), mask);
            receipt.panels(mask);
            return receipt;
        }
    }

    private static final class Section {
        final Receipt[] cells;
        int size;
        boolean shared;
        Section() { cells = new Receipt[PAGE]; }
        Section(Section from) { cells = from.cells.clone(); size = from.size; }
    }

    private static final class Count {
        final Receipt receipt;
        int positions;
        Count(Receipt receipt) { this.receipt = receipt; }
    }

    private final Long2ObjectLinkedOpenHashMap<Section> sections = new Long2ObjectLinkedOpenHashMap<>();
    private final Map<Receipt, Count> histogram = new LinkedHashMap<>();
    private Count last;

    MaterialLedger copy() {
        var copy = new MaterialLedger();
        sections.values().forEach(section -> section.shared = true);
        copy.sections.putAll(sections);
        histogram.forEach((receipt, count) -> {
            var clone = new Count(receipt);
            clone.positions = count.positions;
            copy.histogram.put(receipt, clone);
        });
        return copy;
    }

    private static long origin(BlockPos p) { return BlockPos.asLong(p.getX() & ~15, p.getY() & ~15, p.getZ() & ~15); }
    private static int index(BlockPos p) { return (p.getX() & 15) | ((p.getZ() & 15) << 4) | ((p.getY() & 15) << 8); }
    boolean isEmpty() { return histogram.isEmpty(); }
    int size() { return sections.values().stream().mapToInt(s -> s.size).sum(); }
    Receipt get(BlockPos pos) {
        var section = sections.get(origin(pos));
        return section == null ? null : section.cells[index(pos)];
    }

    // Verify loaded receipts once, not just their totals: swapped old prices could agree in total
    // but make the next single-position edit's summary wrong. Skip runs of the same two references.
    boolean matches(MaterialLedger other) {
        if (sections.size() != other.sections.size()) return false;
        Receipt a = null, b = null;
        for (var entry : sections.long2ObjectEntrySet()) {
            var left = entry.getValue();
            var right = other.sections.get(entry.getLongKey());
            if (right == null || left.size != right.size) return false;
            for (int i = 0; i < PAGE; i++) {
                if (a == left.cells[i] && b == right.cells[i]) continue;
                a = left.cells[i];
                b = right.cells[i];
                if (!java.util.Objects.equals(a, b)) return false;
            }
        }
        return true;
    }

    void put(BlockPos pos, Receipt receipt) {
        long key = origin(pos);
        int index = index(pos);
        var section = sections.get(key);
        var old = section == null ? null : section.cells[index];
        if (old == receipt) return;
        if (section == null) sections.put(key, section = new Section());
        else if (section.shared) sections.put(key, section = new Section(section));
        if (old != null) {
            if (--histogram.get(old).positions == 0) {
                histogram.remove(old);
                last = null;
            }
            section.size--;
        }
        if (receipt != null) {
            if (last == null || last.receipt != receipt) last = histogram.computeIfAbsent(receipt, Count::new);
            last.positions++;
            section.cells[index] = last.receipt;
            section.size++;
        } else {
            section.cells[index] = null;
            if (section.size == 0) sections.remove(key);
        }
    }

    Map<Item, Long> totals() {
        var totals = new LinkedHashMap<Item, Long>();
        for (var count : histogram.values()) for (var part : count.receipt.parts)
            totals.merge(part.key.stack().getItem(), (long) count.positions * part.count, Math::addExact);
        return totals;
    }

    void addTo(Map<Key, Long> delta, BlockPos only, int sign) {
        if (only == null) {
            for (var count : histogram.values()) for (var part : count.receipt.parts)
                delta.merge(part.key, (long) sign * count.positions * part.count, Math::addExact);
        } else {
            var receipt = get(only);
            if (receipt != null) for (var part : receipt.parts)
                delta.merge(part.key, (long) sign * part.count, Math::addExact);
        }
    }

    // 0 means no receipt. A single value fills a homogeneous section, otherwise indices match terrain.
    void save(CompoundTag saved, HolderLookup.Provider registries) {
        if (isEmpty()) return;
        var palette = new ListTag();
        var ids = new java.util.IdentityHashMap<Receipt, Integer>();
        for (var receipt : histogram.keySet()) {
            var entry = new CompoundTag();
            receipt.save(entry, registries);
            palette.add(entry);
            ids.put(receipt, palette.size());
        }
        var pages = new ListTag();
        for (var e : sections.long2ObjectEntrySet()) {
            var page = new CompoundTag();
            page.putLong("Origin", e.getLongKey());
            var cells = e.getValue().cells;
            int n = 1;
            while (n < PAGE && cells[n] == cells[0]) n++;
            int[] data = new int[n == PAGE ? 1 : PAGE];
            for (int i = 0; i < data.length; i++) if (cells[i] != null) data[i] = ids.get(cells[i]);
            page.putIntArray("Ids", data);
            pages.add(page);
        }
        saved.put("PaidPalette", palette);
        saved.put("PaidSections", pages);
    }

    void load(CompoundTag saved, FactoryWorld world, HolderLookup.Provider registries) {
        if (!saved.contains("PaidPalette") && !saved.contains("PaidSections")) return;
        var palette = saved.getList("PaidPalette", Tag.TAG_COMPOUND);
        var pages = saved.getList("PaidSections", Tag.TAG_COMPOUND);
        int limit = world.positionsView().size();
        if (!isEmpty() || palette.isEmpty() || palette.size() > limit || limit > FactoryImporter.MAX_BLOCKS
                || pages.isEmpty() || pages.size() > 9 * 9 * 9) throw new IllegalArgumentException("Invalid paid palette");
        var receipts = new Receipt[palette.size() + 1];
        for (int id = 1; id < receipts.length; id++) receipts[id] = Receipt.read(palette.getCompound(id - 1), registries);
        var pos = new BlockPos.MutableBlockPos();
        for (int n = 0; n < pages.size(); n++) {
            var page = pages.getCompound(n);
            var start = BlockPos.of(page.getLong("Origin"));
            var data = page.getIntArray("Ids");
            if (!page.contains("Origin", Tag.TAG_LONG) || origin(start) != start.asLong() || sections.containsKey(start.asLong())
                    || data.length != 1 && data.length != PAGE) throw new IllegalArgumentException("Invalid paid section");
            for (int i = 0; i < PAGE; i++) {
                int id = data.length == 1 ? data[0] : data[i];
                if (id == 0) continue;
                pos.set(start.getX() + (i & 15), start.getY() + (i >> 8), start.getZ() + ((i >> 4) & 15));
                if (id < 0 || id >= receipts.length || world.getBlockState(pos).isAir())
                    throw new IllegalArgumentException("Invalid receipt reference");
                var receipt = receipts[id];
                if (receipt.slots != 0 && (receipt.slots & FactoryMaterials.activeSlots(world, pos)) != receipt.slots)
                    throw new IllegalArgumentException("Invalid paid gauge slots");
                put(pos, receipt);
            }
            if (!sections.containsKey(start.asLong())) throw new IllegalArgumentException("Empty paid section");
        }
        if (histogram.size() != palette.size()) throw new IllegalArgumentException("Duplicate or unused receipt");
    }
}
