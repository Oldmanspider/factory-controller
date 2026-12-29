package dev.factorycontroller;

import java.util.AbstractList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock;
import com.simibubi.create.content.redstone.link.RedstoneLinkBlock;
import dev.factorycontroller.FactorySnapshot.Cell;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.levelgen.structure.BoundingBox;

/** Immutable, structurally shared client geometry. A dense section does not retain 4096 Cell/BlockPos pairs. */
final class SectionCells extends AbstractList<Cell> {
    static final int SIDE = 16, VOLUME = SIDE * SIDE * SIDE;
    // A 128-wide box starting off the grid can intersect 9 sections on each axis.
    static final int MAX_SECTIONS = 9 * 9 * 9;
    static BlockPos origin(BlockPos p) { return new BlockPos(p.getX() & -16, p.getY() & -16, p.getZ() & -16); }
    static int index(BlockPos p) { return (p.getX() & 15) | (p.getZ() & 15) << 4 | (p.getY() & 15) << 8; }
    static BlockPos local(BlockPos p, int i) { return p.offset(i & 15, i >> 8, i >> 4 & 15); }
    static void check(boolean valid) { if (!valid) throw new IllegalArgumentException("Invalid preview section"); }

    // Routing only, not admission. Everything else (including BE-backed blocks) uses the state pages.
    static boolean device(BlockState state) {
        return state.getBlock() instanceof FactoryPanelBlock || state.getBlock() instanceof RedstoneLinkBlock || Templates.block(state);
    }

    static boolean signal(BlockState state) {
        return state.hasProperty(BlockStateProperties.POWER) || state.hasProperty(BlockStateProperties.POWERED)
                || state.hasProperty(BlockStateProperties.LIT);
    }

    static final class Terrain extends AbstractList<Cell> {
        private final BlockPos base;
        private final BlockState[] states;
        private final short[] indices;
        private final BoundingBox bounds;
        private final boolean hasStatic, hasSignal;

        // Takes ownership of a freshly decoded array, never an array still under construction.
        Terrain(BlockPos base, BlockState[] states) {
            check(base.equals(origin(base)) && states.length == VOLUME);
            this.base = base.immutable();
            this.states = states;
            int n = 0, x0 = 16, y0 = 16, z0 = 16, x1 = 0, y1 = 0, z1 = 0;
            boolean plain = false, signal = false;
            BlockState last = null;
            for (int i = 0; i < VOLUME; i++) if (states[i] != null) {
                if (states[i] != last && !(plain && signal)) {
                    last = states[i];
                    if (SectionCells.signal(last)) signal = true;
                    else plain = true;
                }
                int x = i & 15, y = i >> 8, z = i >> 4 & 15;
                x0 = Math.min(x0, x); y0 = Math.min(y0, y); z0 = Math.min(z0, z);
                x1 = Math.max(x1, x); y1 = Math.max(y1, y); z1 = Math.max(z1, z);
                n++;
            }
            check(n > 0);
            hasStatic = plain;
            hasSignal = signal;
            var lo = base.offset(x0, y0, z0);
            var hi = base.offset(x1, y1, z1);
            check(Level.isInSpawnableBounds(lo) && Level.isInSpawnableBounds(hi));
            bounds = new BoundingBox(lo).encapsulate(hi);
            indices = n == VOLUME ? null : new short[n];
            if (indices != null) for (int i = 0, k = 0; i < VOLUME; i++) if (states[i] != null) indices[k++] = (short)i;
        }
        BlockState state(int i) { return states[i]; }
        boolean hasLayer(boolean signal) { return signal ? hasSignal : hasStatic; }
        boolean mixed() { return hasStatic && hasSignal; }
        int occupiedIndex(int i) { return indices == null ? i : indices[i]; }
        @Override public int size() { return indices == null ? VOLUME : indices.length; }
        @Override public Cell get(int i) {
            int id = occupiedIndex(i);
            return new Cell(local(base, id), states[id]);
        }
    }

    private final Map<BlockPos, Terrain> terrain;
    private final List<Cell> devices;
    private final Map<BlockPos, Cell> deviceIndex;
    private final Map<BlockPos, List<Cell>> regions;
    private final List<List<Cell>> slices;
    private final int[] end;
    private final BoundingBox bounds;

    private static final class Mixed extends AbstractList<Cell> {
        private final List<Cell> blocks, devices;
        Mixed(List<Cell> blocks, List<Cell> devices) { this.blocks = blocks; this.devices = List.copyOf(devices); }
        @Override public int size() { return blocks.size() + devices.size(); }
        @Override public Cell get(int i) { return i < blocks.size() ? blocks.get(i) : devices.get(i - blocks.size()); }
    }

    SectionCells(Map<BlockPos, Terrain> terrain, List<Cell> devices, SectionCells previous) {
        check(terrain.size() <= MAX_SECTIONS && devices.size() <= FactoryImporter.MAX_PANELS + FactoryImporter.MAX_LINKS);
        this.terrain = Map.copyOf(terrain);
        this.devices = List.copyOf(devices);
        deviceIndex = new HashMap<>();
        var all = new LinkedHashMap<BlockPos,List<Cell>>();
        BoundingBox box = null;
        for (var entry : terrain.entrySet()) {
            var region = entry.getValue();
            check(entry.getKey().equals(region.base));
            all.put(entry.getKey(), region);
            if (box == null) box = new BoundingBox(region.bounds.minX(), region.bounds.minY(), region.bounds.minZ(),
                    region.bounds.maxX(), region.bounds.maxY(), region.bounds.maxZ());
            else box.encapsulate(region.bounds);
        }
        var grouped = new HashMap<BlockPos, java.util.ArrayList<Cell>>();
        for (var cell : devices) {
            var p = cell.pos();
            var key = origin(p);
            var region = terrain.get(key);
            check(deviceIndex.put(p, cell) == null && (region == null || region.states[index(p)] == null));
            if (box == null) box = new BoundingBox(p); else box.encapsulate(p);
            grouped.computeIfAbsent(key, unused -> new java.util.ArrayList<>()).add(cell);
        }
        grouped.forEach((key, group) -> {
            var blocks = all.getOrDefault(key, List.of());
            if (previous != null && previous.regions.get(key) instanceof Mixed old
                    && old.blocks == blocks && old.devices.equals(group)) all.put(key, old);
            else all.put(key, new Mixed(blocks, group));
        });
        bounds = box;
        check(box == null || Math.max(box.getXSpan(), Math.max(box.getYSpan(), box.getZSpan())) <= FactoryImporter.MAX_SIDE);
        regions = java.util.Collections.unmodifiableMap(all);
        slices = List.copyOf(all.values());
        end = new int[slices.size()];
        int count = 0;
        for (int i = 0; i < end.length; i++) end[i] = count += slices.get(i).size();
        check(count <= FactoryImporter.MAX_BLOCKS);
    }

    static SectionCells of(List<Cell> source) {
        if (source instanceof SectionCells sections) return sections;
        var blocks = new HashMap<BlockPos,BlockState[]>();
        var devices = new java.util.ArrayList<Cell>();
        for (var c : source) {
            if (device(c.state()))
                devices.add(c);
            else {
                var values = blocks.computeIfAbsent(origin(c.pos()), unused -> new BlockState[VOLUME]);
                check(values[index(c.pos())] == null);
                values[index(c.pos())] = c.state();
            }
        }
        var map = new HashMap<BlockPos,Terrain>();
        blocks.forEach((base, states) -> map.put(base, new Terrain(base, states)));
        return new SectionCells(map, devices, null);
    }
    Map<BlockPos,List<Cell>> regions() { return regions; }
    Map<BlockPos,Terrain> terrain() { return terrain; }
    List<Cell> devices() { return devices; }
    BoundingBox bounds() { return bounds == null ? null : new BoundingBox(bounds.minX(), bounds.minY(), bounds.minZ(),
            bounds.maxX(), bounds.maxY(), bounds.maxZ()); }
    boolean sameTerrain(BlockPos base, SectionCells old) { return old != null && terrain.get(base) == old.terrain.get(base); }
    Cell at(BlockPos pos) {
        var region = terrain.get(origin(pos));
        var state = region == null ? null : region.states[index(pos)];
        return state != null ? new Cell(pos, state) : deviceIndex.get(pos);
    }
    @Override public int size() { return end.length == 0 ? 0 : end[end.length - 1]; }
    @Override public Cell get(int i) {
        Objects.checkIndex(i, size());
        int section = Arrays.binarySearch(end, i + 1);
        if (section < 0) section = ~section;
        return slices.get(section).get(section == 0 ? i : i - end[section - 1]);
    }
}
