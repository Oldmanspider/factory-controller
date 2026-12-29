package dev.factorycontroller;

import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.BitSet;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.BoundingBox;

/** Catnip's backing map. Only devices require individual keys. A retained page is never mutated. */
final class FactoryBlockMap extends AbstractMap<BlockPos, BlockState> {
    private static final class Page {
        final BlockState[] states = new BlockState[SectionCells.VOLUME];
        private BitSet candidates;
        int count;
        boolean shared;
        void set(int i, BlockState state) {
            states[i] = state;
            if (state != null && state.hasBlockEntity()) {
                if (candidates == null) candidates = new BitSet();
                candidates.set(i);
            } else if (candidates != null) candidates.clear(i);
        }
        Page writable() {
            if (!shared) return this;
            var p = new Page();
            System.arraycopy(states, 0, p.states, 0, states.length);
            if (candidates != null) p.candidates = (BitSet) candidates.clone();
            p.count = count;
            return p;
        }
    }
    private final Map<BlockPos, Page> pages = new HashMap<>();
    private final Map<BlockPos, BlockState> devices = new HashMap<>();
    private final TreeMap<Integer,Integer> xs = new TreeMap<>(), ys = new TreeMap<>(), zs = new TreeMap<>();
    private int size;

    Map<BlockPos,BlockState> devices() { return Collections.unmodifiableMap(devices); }
    // Built on write/decode. No per-tick world scan and no extra per-cell keys in dense layouts.
    void forEachCandidate(java.util.function.BiConsumer<BlockPos, BlockState> action) {
        pages.forEach((base, page) -> {
            var mask = page.candidates;
            if (mask == null) return;
            for (int i = mask.nextSetBit(0); i >= 0; i = mask.nextSetBit(i + 1))
                action.accept(SectionCells.local(base, i), page.states[i]);
        });
    }
    @Override public int size() { return size; }
    @Override public boolean containsKey(Object key) { return get(key) != null; }
    @Override public BlockState get(Object key) {
        if (!(key instanceof BlockPos pos)) return null;
        var page = pages.get(SectionCells.origin(pos));
        var state = page == null ? null : page.states[SectionCells.index(pos)];
        return state == null ? devices.get(pos) : state;
    }
    private static void adjust(TreeMap<Integer,Integer> axis, int x, int amount) {
        if (axis.merge(x, amount, Integer::sum) == 0) axis.remove(x);
    }
    private void adjust(BlockPos p, int amount) {
        size += amount;
        adjust(xs, p.getX(), amount); adjust(ys, p.getY(), amount); adjust(zs, p.getZ(), amount);
    }
    private static boolean fits(TreeMap<Integer,Integer> axis, int x) {
        return axis.isEmpty() || (long)Math.max(axis.lastKey(), x) - Math.min(axis.firstKey(), x) < FactoryImporter.MAX_SIDE;
    }
    boolean fits(BlockPos p) { return fits(xs,p.getX()) && fits(ys,p.getY()) && fits(zs,p.getZ()); }
    boolean withinBounds() {
        return size == 0 || fits(xs,xs.firstKey()) && fits(ys,ys.firstKey()) && fits(zs,zs.firstKey());
    }
    BoundingBox bounds() {
        return size == 0 ? new BoundingBox(BlockPos.ZERO) : new BoundingBox(xs.firstKey(), ys.firstKey(), zs.firstKey(),
                xs.lastKey(), ys.lastKey(), zs.lastKey());
    }
    @Override public BlockState put(BlockPos pos, BlockState state) {
        var before = get(pos);
        if (state == before) return before;
        if (before == null) adjust(pos,1);
        boolean device = SectionCells.device(state);
        boolean wasDevice = before != null && SectionCells.device(before);
        if (device) devices.put(pos.immutable(),state);
        else if (wasDevice) devices.remove(pos);
        if (!device || before != null && !wasDevice) {
            var base = SectionCells.origin(pos);
            var page = pages.get(base);
            if (page == null || page.shared) pages.put(base, page = page == null ? new Page() : page.writable());
            int i = SectionCells.index(pos);
            if (page.states[i] == null) page.count++;
            page.set(i, device ? null : state);
            if (page.states[i] == null && --page.count == 0) pages.remove(base);
        }
        return before;
    }
    @Override public BlockState remove(Object key) {
        if (!(key instanceof BlockPos pos)) return null;
        var before = get(pos);
        if (before == null) return null;
        if (SectionCells.device(before)) devices.remove(pos);
        else {
            var base = SectionCells.origin(pos);
            var page = pages.get(base);
            if (page.count == 1) pages.remove(base);
            else {
                if (page.shared) pages.put(base, page = page.writable());
                page.set(SectionCells.index(pos), null);
                page.count--;
            }
        }
        adjust(pos,-1);
        return before;
    }
    @Override public void clear() { pages.clear(); devices.clear(); xs.clear(); ys.clear(); zs.clear(); size = 0; }
    @Override public Set<Entry<BlockPos,BlockState>> entrySet() {
        return new AbstractSet<>() {
            @Override public int size() { return FactoryBlockMap.this.size; }
            @Override public Iterator<Entry<BlockPos,BlockState>> iterator() {
                return new com.google.common.collect.AbstractIterator<>() {
                    final Iterator<Entry<BlockPos,Page>> regions = pages.entrySet().iterator();
                    final Iterator<Entry<BlockPos,BlockState>> entities = devices.entrySet().iterator();
                    Entry<BlockPos,Page> current;
                    int cursor;
                    @Override protected Entry<BlockPos,BlockState> computeNext() {
                        while (true) {
                            if (current == null || cursor == SectionCells.VOLUME) {
                                if (!regions.hasNext()) return entities.hasNext() ? Map.Entry.copyOf(entities.next()) : endOfData();
                                current = regions.next(); cursor = 0;
                            }
                            int i = cursor++;
                            var state = current.getValue().states[i];
                            if (state != null) return Map.entry(SectionCells.local(current.getKey(),i),state);
                        }
                    }
                };
            }
        };
    }
    Map<BlockPos,BlockState[]> terrain() {
        var result = new HashMap<BlockPos,BlockState[]>();
        pages.forEach((pos, page) -> { page.shared = true; result.put(pos, page.states); });
        return Map.copyOf(result);
    }
    void shareTerrainFrom(FactoryBlockMap old) {
        if (!pages.isEmpty() || !devices.equals(old.devices)) throw new IllegalStateException("Changed devices while cloning");
        old.pages.values().forEach(p -> p.shared = true);
        pages.putAll(old.pages);
        xs.putAll(old.xs); ys.putAll(old.ys); zs.putAll(old.zs); size = old.size;
    }
    ListTag saveSections() {
        var result = new ListTag();
        pages.forEach((base, page) -> {
            var tag = new CompoundTag();
            tag.putLong("Origin", base.asLong());
            var palette = new ListTag();
            var ids = new IdentityHashMap<BlockState,Integer>();
            var states = page.states;
            int n = 1;
            while (n < states.length && states[n] == states[0]) n++;
            int[] data = new int[n == states.length ? 1 : states.length];
            for (int i = 0; i < data.length; i++) if (states[i] != null) {
                data[i] = ids.computeIfAbsent(states[i], state -> {
                    palette.add(NbtUtils.writeBlockState(state));
                    return palette.size();
                });
            }
            tag.putIntArray("Ids", data); tag.put("Palette",palette); result.add(tag);
        });
        return result;
    }
    // Only called while constructing an unpublished world. Devices have already been restored by Catnip.
    // Decode directly into final pages, aggregating the three axis indexes before touching the trees.
    void restoreTerrain(FactoryLevel level, CompoundTag saved, HolderLookup.Provider registries) {
        if (level.grid != this || !pages.isEmpty()) throw new IllegalStateException("Expected fresh terrain");
        if (!(saved.get("Sections") instanceof ListTag list) || list.size() > SectionCells.MAX_SECTIONS
                || !list.isEmpty() && list.getElementType() != Tag.TAG_COMPOUND) throw new IllegalArgumentException("Invalid sections");
        var blocks = registries.lookupOrThrow(Registries.BLOCK);
        int expected = saved.getInt("CellCount");
        var shells = new java.util.HashMap<BlockPos, BlockState>();
        var origins = new java.util.HashSet<BlockPos>();
        for (var raw : list) {
            var page = (CompoundTag)raw;
            var base = BlockPos.of(page.getLong("Origin"));
            var ids = page.getIntArray("Ids");
            var palette = page.getList("Palette", Tag.TAG_COMPOUND);
            if (!page.contains("Origin", Tag.TAG_LONG) || !base.equals(SectionCells.origin(base)) || !origins.add(base)
                    || ids.length != 1 && ids.length != SectionCells.VOLUME || palette.isEmpty() || palette.size() > ids.length)
                throw new IllegalArgumentException("Invalid terrain page");
            var states = new BlockState[palette.size()+1];
            for (int i = 1; i < states.length; i++) {
                var encoded = palette.getCompound(i-1);
                var state = NbtUtils.readBlockState(blocks, encoded);
                // This format only stores our own canonical states. Do not accept NbtUtils' fallback
                // to a default property value when the actual saved property is no longer available.
                if (SectionCells.device(state) && !Templates.block(state) || state.isAir() || state.is(net.minecraft.world.level.block.Blocks.STRUCTURE_VOID)
                        || !NbtUtils.writeBlockState(state).equals(encoded))
                    throw new IllegalArgumentException("Invalid terrain palette");
                states[i] = state;
            }
            var decoded = new Page();
            int[] xCount = new int[16], yCount = new int[16], zCount = new int[16];
            var used = new java.util.BitSet();
            for (int i = 0; i < SectionCells.VOLUME; i++) {
                int id = ids.length == 1 ? ids[0] : ids[i];
                if (id == 0) continue;
                if (id < 0 || id >= states.length) throw new IllegalArgumentException("Invalid terrain cell");
                if (Templates.block(states[id])) {
                    if (shells.size() >= FactoryImporter.MAX_PANELS) throw new IllegalArgumentException("Too many old templates");
                    shells.put(SectionCells.local(base, i), states[id]);
                    used.set(id);
                    continue;
                }
                decoded.set(i, states[id]);
                decoded.count++;
                xCount[i & 15]++; yCount[i >> 8]++; zCount[i >> 4 & 15]++;
                used.set(id);
            }
            if (used.cardinality() != palette.size()) throw new IllegalArgumentException("Unused terrain palette entry");
            if (decoded.count == 0) continue;
            size += decoded.count;
            if (size > expected) throw new IllegalArgumentException("Too many terrain cells");
            for (int i = 0; i < 16; i++) {
                if (xCount[i] != 0) adjust(xs, base.getX() + i, xCount[i]);
                if (yCount[i] != 0) adjust(ys, base.getY() + i, yCount[i]);
                if (zCount[i] != 0) adjust(zs, base.getZ() + i, zCount[i]);
            }
            // The host's build height and horizontal bounds form a box. Check occupied extrema,
            // not section origins: a sparse page may straddle the host's build limit.
            if (!withinBounds() || !level.isLoaded(new BlockPos(xs.firstKey(), ys.firstKey(), zs.firstKey()))
                    || !level.isLoaded(new BlockPos(xs.lastKey(), ys.lastKey(), zs.lastKey())))
                throw new IllegalArgumentException("Terrain outside virtual bounds");
            pages.put(base, decoded);
        }
        for (var pos : devices.keySet()) {
            var page = pages.get(SectionCells.origin(pos));
            if (page != null && page.states[SectionCells.index(pos)] != null)
                throw new IllegalArgumentException("Terrain overlaps a device");
        }
        level.refreshBounds();
        level.geometryVersion += size - devices.size();
        for (var shell : shells.entrySet()) {
            if (containsKey(shell.getKey()) || !level.setBlock(shell.getKey(), shell.getValue(), 0))
                throw new IllegalArgumentException("Invalid old template location");
        }
    }
}
