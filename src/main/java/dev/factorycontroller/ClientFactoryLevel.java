package dev.factorycontroller;

import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.mojang.logging.LogUtils;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBehaviour;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlockEntity;
import dev.factorycontroller.FactorySnapshot.Gauge;
import net.createmod.catnip.levelWrappers.SchematicLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.lighting.LevelLightEngine;

/** One read-only Catnip world per open canvas. The host supplies registries, never block data. */
final class ClientFactoryLevel extends SchematicLevel {
    private final LevelLightEngine lights = new LevelLightEngine(getChunkSource(), false, false);
    private FactorySnapshot current;
    private SectionCells index;
    private final Map<BlockPos, List<Gauge>> applied = new java.util.HashMap<>();
    private final Map<BlockPos, Templates.Board> templates = new java.util.HashMap<>();
    private boolean closed;

    ClientFactoryLevel(Level host) {
        super(BlockPos.ZERO, host);
        if (!isClientSide()) throw new IllegalArgumentException("A preview requires a client level");
        renderMode = true; // No synthetic printer floor.
        // Catnip's lazy BE factory tests blocks.containsKey(). Give it a view of the same
        // immutable index as the picker; don't expand compact sections into a second world map.
        blocks = Collections.unmodifiableMap(new AbstractMap<BlockPos, BlockState>() {
            @Override public int size() { return index == null ? 0 : index.size(); }
            @Override public boolean containsKey(Object key) { return get(key) != null; }
            @Override public BlockState get(Object key) {
                var cell = index != null && key instanceof BlockPos pos ? index.at(pos) : null;
                return cell == null ? null : cell.state();
            }
            @Override public Set<Entry<BlockPos, BlockState>> entrySet() {
                return new AbstractSet<>() {
                    @Override public int size() { return blocks.size(); }
                    @Override public Iterator<Entry<BlockPos, BlockState>> iterator() {
                        if (index == null) return Collections.emptyIterator();
                        return index.regions().values().stream().flatMap(List::stream)
                                .map(c -> Map.entry(c.pos(), c.state())).iterator();
                    }
                };
            }
        });
    }

    boolean belongsTo(Level host) { return !closed && level == host; }
    SectionCells cells() { return index; }
    Gauge gauge(com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition key) {
        for (var gauge : applied.getOrDefault(key.pos(), List.of())) if (gauge.key().equals(key)) return gauge;
        return null;
    }

    void update(FactorySnapshot view, HolderLookup.Provider registries) {
        if (closed) throw new IllegalStateException("Closed factory preview");
        if (current == view) return;
        boolean geometry = current == null || current.cells() != view.cells();
        boolean sameGauges = current != null && current.gauges() == view.gauges();
        current = view;
        boolean deviceChange = geometry && install(SectionCells.of(view.cells()));
        if (!deviceChange && sameGauges) return;
        var slots = new java.util.HashMap<BlockPos, List<Gauge>>();
        for (var gauge : view.gauges())
            slots.computeIfAbsent(gauge.key().pos(), p -> new java.util.ArrayList<>(4)).add(gauge);
        // A board with zero remaining slots must also receive the whole-board update.
        var iterator = blockEntities.values().iterator();
        while (iterator.hasNext()) {
            var board = iterator.next();
            var pos = board.getBlockPos();
            var group = slots.getOrDefault(pos, List.of());
            if (group.equals(applied.get(pos))) continue;
            try {
                if (board instanceof FactoryPanelBlockEntity ordinary) FactorySnapshot.applySlots(ordinary, registries, group);
                else {
                    var data = new net.minecraft.nbt.CompoundTag();
                    for (var gauge : group) data.put(gauge.key().slot().getSerializedName(), templateTag(gauge, registries));
                    templates.get(pos).read(data, new java.util.UUID(0, 0), registries);
                }
                applied.put(pos, group);
            } catch (RuntimeException | LinkageError incompatibleBehaviour) {
                // An add-on may reject a display-only tag. Never expose a half-read board to the model.
                iterator.remove();
                templates.remove(pos);
                applied.remove(pos);
                renderedBlockEntities.remove(board);
                DeviceLifetime.detach(this, board);
                LogUtils.getLogger().debug("Using preview parts instead of a native board", incompatibleBehaviour);
            }
        }
    }

    static net.minecraft.nbt.CompoundTag templateTag(Gauge gauge, HolderLookup.Provider registries) {
        var tag = gauge.display(registries);
        tag.putBoolean("DemandMode", gauge.demand());
        tag.putInt("LevelInStorage", gauge.stock());
        var edges = new java.util.ArrayList<com.simibubi.create.content.logistics.factoryBoard.FactoryPanelConnection>();
        for (int i = 0; i < gauge.inputs().size(); i++) edges.add(new com.simibubi.create.content.logistics.factoryBoard.FactoryPanelConnection(
                gauge.inputs().get(i), gauge.inputAmounts().get(i)));
        tag.put("TargetedBy", com.simibubi.create.content.logistics.factoryBoard.FactoryPanelConnection.CODEC.listOf()
                .encodeStart(net.minecraft.nbt.NbtOps.INSTANCE, edges).getOrThrow());
        return tag;
    }

    com.simibubi.create.foundation.blockEntity.behaviour.filtering.FilteringBehaviour behaviour(
            com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition key) {
        var entity = blockEntities.get(key.pos());
        if (closed || !DeviceLifetime.live(this, entity, key.pos(), getBlockState(key.pos()))) return null;
        var template = templates.get(key.pos());
        var result = template == null ? FactoryPanelBehaviour.at(this, key) : template.slots.get(key.slot());
        return result != null && result.blockEntity == entity && result.isActive() ? result : null;
    }

    private boolean install(SectionCells cells) {
        boolean sameDevices = index != null && index.devices() == cells.devices();
        index = cells;
        bounds = cells.isEmpty() ? new BoundingBox(BlockPos.ZERO) : cells.bounds();
        if (sameDevices) return false; // Streaming more terrain from the same manifest.
        var iterator = blockEntities.values().iterator();
        while (iterator.hasNext()) {
            var old = iterator.next();
            var state = blocks.get(old.getBlockPos());
            if (state != old.getBlockState()) applied.remove(old.getBlockPos());
            if (state != null && state.getBlock() == old.getBlockState().getBlock()) {
                if (state != old.getBlockState()) old.setBlockState(state); // Includes POWERED-only changes.
                continue;
            }
            iterator.remove();
            templates.remove(old.getBlockPos());
            DeviceLifetime.detach(this, old);
        }
        renderedBlockEntities.clear();
        renderedBlockEntities.addAll(blockEntities.values());
        // Only this call may run Catnip's lazy factory. Radio cells are models, not network members.
        for (var cell : cells.devices()) {
            boolean template = Templates.block(cell.state());
            if ((!template && !(cell.state().getBlock() instanceof FactoryPanelBlock)) || blockEntities.containsKey(cell.pos())) continue;
            BlockEntity entity = super.getBlockEntity(cell.pos());
            if (template && Templates.entity(entity)) {
                templates.put(cell.pos(), new Templates.Board(entity));
            } else if (entity != null && !(entity instanceof FactoryPanelBlockEntity)) {
                blockEntities.remove(cell.pos());
                renderedBlockEntities.remove(entity);
                DeviceLifetime.detach(this, entity);
            }
        }
        return true;
    }

    /** Only changes to these fields require panel geometry to be uploaded again. */
    record Skin(Item item, boolean bulb, boolean restocker, boolean red, boolean nativeSlot, NativeFrame.Type device) {
        Skin(Item item, boolean bulb, boolean restocker, boolean red, boolean nativeSlot) {
            this(item, bulb, restocker, red, nativeSlot, null);
        }
    }

    Skin skin(Gauge gauge) {
        var source = behaviour(gauge.key());
        if (templates.containsKey(gauge.key().pos())) return new Skin(gauge.item(), false, false, false, source != null);
        var panel = source instanceof FactoryPanelBehaviour ordinary ? ordinary : null;
        // All four audited getModel methods return a constant per type. Light and values are dynamic.
        if (gauge.device() != null) return new Skin(gauge.item(), false, false, false,
                PanelDevices.custom(panel), gauge.device().type());
        // The mirror deliberately has no real address or graph. Missing-address is a public flag.
        if (panel == null) return new Skin(gauge.item(), gauge.amount() > 0, gauge.restocker(),
                gauge.powered() || gauge.missingAddress(), false);
        return new Skin(panel.getFilter().getItem(), panel.getAmount() > 0, panel.panelBE().restocker,
                panel.redstonePowered || gauge.missingAddress(), true);
    }

    @Override public long getGameTime() { return current == null ? 0 : current.gameTime(); }
    @Override public BlockState getBlockState(BlockPos pos) {
        var cell = index == null ? null : index.at(pos);
        return cell == null ? Blocks.AIR.defaultBlockState() : cell.state();
    }
    @Override public boolean isLoaded(BlockPos pos) { return !closed && blocks.containsKey(pos); }
    @Override public BlockEntity getBlockEntity(BlockPos pos) { return blockEntities.get(pos); }
    @Override protected BlockState processBlockStateForPrinting(BlockState state) { return state; }
    @Override public Set<BlockPos> getAllPositions() { return Collections.unmodifiableSet(blocks.keySet()); }
    @Override public Map<BlockPos, BlockState> getBlockMap() { return blocks; }
    @Override public Iterable<BlockEntity> getBlockEntities() { return Collections.unmodifiableCollection(blockEntities.values()); }
    @Override public Iterable<BlockEntity> getRenderedBlockEntities() { return Collections.unmodifiableList(renderedBlockEntities); }
    @Override public LevelLightEngine getLightEngine() { return lights; }
    @Override public Holder<Biome> getUncachedNoiseBiome(int x, int y, int z) { return getBiome(BlockPos.ZERO); }
    @Override public boolean addFreshEntity(Entity entity) { return false; }
    @Override public boolean setBlock(BlockPos pos, BlockState state, int flags) { return false; }
    @Override public boolean setBlock(BlockPos pos, BlockState state, int flags, int depth) { return false; }
    @Override public boolean destroyBlock(BlockPos pos, boolean drops, Entity actor, int depth) { return false; }
    @Override public void setBlockEntity(BlockEntity entity) { throw new UnsupportedOperationException("Read-only preview"); }
    @Override public void removeBlockEntity(BlockPos pos) {}
    @Override public void blockEntityChanged(BlockPos pos) {}

    @Override public void close() {
        if (closed) return;
        closed = true;
        current = null;
        try {
            blockEntities.values().forEach(entity -> DeviceLifetime.detach(this, entity));
        } finally {
            blockEntities.clear();
            templates.clear();
            renderedBlockEntities.clear();
            entities.clear();
            index = null;
            applied.clear();
            bounds = new BoundingBox(BlockPos.ZERO);
        }
    }
}
