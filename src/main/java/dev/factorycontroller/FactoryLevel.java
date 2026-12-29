package dev.factorycontroller;

import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.TreeMap;

import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlockEntity;
import com.simibubi.create.content.redstone.link.RedstoneLinkBlock;
import com.simibubi.create.content.redstone.link.RedstoneLinkBlockEntity;
import net.createmod.catnip.levelWrappers.SchematicLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.TickRateManager;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityTicker;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.saveddata.maps.MapId;
import net.minecraft.world.scores.Scoreboard;
import net.neoforged.neoforge.event.level.ExplosionEvent;

/** Catnip owns the local chunk source and native BE lifecycle, backed by a segmented block map. */
final class FactoryLevel extends SchematicLevel {
    final FactoryBlockMap grid = new FactoryBlockMap();
    private final FactoryWorld world;
    boolean pairing;
    private final TreeMap<BlockPos, FactoryPanelBlockEntity> boards = new TreeMap<>();
    final TreeMap<BlockPos, Templates.Board> templates = new TreeMap<>();
    final TemplateOrders orders;
    final Collection<FactoryPanelBlockEntity> instruments = Collections.unmodifiableCollection(boards.values());
    private List<GaugeTick> tickers;
    private final VirtualTickers additional = new VirtualTickers();
    private boolean tickingAdditional;
    private Scoreboard scoreboard;
    private TickRateManager clock;
    final FactoryRadio radio = new FactoryRadio();
    private boolean boundsDirty;
    long geometryVersion;
    private boolean closed;

    FactoryLevel(Level host, FactoryWorld world) {
        super(BlockPos.ZERO, host);
        blocks = grid;
        this.world = world;
        orders = new TemplateOrders(world.frequency());
        renderMode = true; // Don't insert the printer's synthetic dirt floor below the layout.
    }

    @Override public java.util.Set<BlockPos> getAllPositions() { return Collections.unmodifiableSet(grid.keySet()); }
    @Override public java.util.Map<BlockPos,BlockState> getBlockMap() { return Collections.unmodifiableMap(grid); }

    ListTag saveBlocks(HolderLookup.Provider registries, boolean devicesOnly) {
        var entries = new ListTag();
        (devicesOnly ? grid.devices() : blocks).forEach((pos, state) -> {
            var entry = new CompoundTag();
            entry.putLong("Pos", pos.asLong());
            entry.put("State", NbtUtils.writeBlockState(state));
            if (!devicesOnly) world.materials.save(pos, entry, registries);
            if (blockEntities.get(pos) instanceof FactoryPanelBlockEntity board) {
                entry.put("Board", PanelDevices.save(board, registries));
            } else if (blockEntities.get(pos) instanceof RedstoneLinkBlockEntity) {
                entry.put("Link", radio.save(pos, registries));
            } else if (templates.containsKey(pos)) {
                entry.put("Template", templates.get(pos).save(registries));
                entry.putLong("OrderAddress", orders.address(pos).asLong());
            }
            entries.add(entry);
        });
        return entries;
    }

    void restoreBoard(BlockPos pos, CompoundTag saved, HolderLookup.Provider registries) {
        if (!(blockEntities.get(pos) instanceof FactoryPanelBlockEntity board))
            throw new IllegalArgumentException("Missing virtual factory gauge");
        // This is the validated disk schema or the importer's rebuilt data, never external BE NBT.
        var data = saved.copy();
        for (var slot : board.panels.keySet()) {
            var key = com.simibubi.create.foundation.utility.CreateLang.asId(slot.name());
            if (data.contains(key)) {
                var source = data.getCompound(key);
                source.putUUID("Freq", world.frequency());
                if (FluidGauges.usable(source)) FluidGauges.prepare(board, slot);
            }
        }
        board.loadCustomOnly(AddonPanels.forRead(data), registries);
        bind(board);
        AddonPanels.restored(board, data);
    }

    @Override public long getGameTime() { return world.gameTime(); }
    // WrappedLevel delegates these mutable services to the host. Never allocate a real map id,
    // expose the host's score objectives or hand a native ticker the server's tick controller.
    @Override public MapId getFreeMapId() { throw new UnsupportedOperationException("No virtual maps"); }
    @Override public Scoreboard getScoreboard() {
        if (scoreboard == null) scoreboard = new Scoreboard();
        return scoreboard;
    }
    @Override public TickRateManager tickRateManager() {
        if (clock == null) clock = new TickRateManager();
        return clock;
    }
    @Override public List<Entity> getEntityList() { return List.of(); }
    boolean ordersEnabled() { return !closed && world.published() && world.running(); }
    @Override public boolean isLoaded(BlockPos pos) { return !closed && (isInWorldBounds(pos) || ordersEnabled() && orders.resolve(pos) != null); }
    // Do not let Catnip lazily instantiate a skipped device. Runtime entities are local to this level.
    @Override public BlockEntity getBlockEntity(BlockPos pos) {
        var alias = orders.resolve(pos);
        if (alias != null && ordersEnabled()) return alias;
        var state = blocks.get(pos);
        return state != null && SectionCells.device(state) ? super.getBlockEntity(pos) : additional.get(pos);
    }
    @Override protected BlockState processBlockStateForPrinting(BlockState state) { return state; }

    private void bind(BlockEntity entity) {
        if (entity instanceof FactoryPanelBlockEntity board)
            board.panels.values().forEach(panel -> {
                if (!PanelDevices.custom(panel)) panel.setNetwork(world.frequency());
                else if (panel.isActive() && (!world.frequency().equals(panel.network)
                        || NativeSlots.type(panel).stock() && !ordersEnabled()))
                    throw new IllegalStateException("Unpublished or foreign logistics device");
            });
    }

    @Override protected void onBEadded(BlockEntity entity, BlockPos pos) {
        super.onBEadded(entity, pos);
        bind(entity);
    }

    void tickAdditional() {
        if (closed || !world.running() || !world.published()) return;
        tickingAdditional = true;
        try { additional.tick(this); }
        catch (RuntimeException | LinkageError error) { additional.clear(this); throw error; }
        finally { tickingAdditional = false; }
    }

    // Boards and radios are absent from the terrain index and never double-tick.
    private record GaugeTick(FactoryPanelBlockEntity board, BlockState state,
                             BlockEntityTicker<FactoryPanelBlockEntity> ticker) {}

    @SuppressWarnings("unchecked")
    private GaugeTick tickerFor(FactoryPanelBlockEntity board) {
        var state = board.getBlockState();
        var type = (BlockEntityType<FactoryPanelBlockEntity>) board.getType();
        var ticker = state.getTicker(this, type);
        if (ticker == null || !type.isValid(state)) throw new IllegalStateException("Missing factory gauge ticker");
        return new GaugeTick(board, state, ticker);
    }

    void tickGauges(boolean networkReady) {
        if (closed || !world.running()) return;
        if (tickers == null) tickers = instruments.stream().map(this::tickerFor).toList();
        // Bind the entire graph before the first gauge can resolve a source, even across board order.
        var schedule = tickers;
        for (var entry : schedule) {
            var board = entry.board;
            if (!DeviceLifetime.live(this, board, board.getBlockPos(), entry.state)
                    || boards.get(board.getBlockPos()) != board) continue;
            bind(board);
            AddonPanels.check(board);
            FactoryLogistics.checkConnections(this, board);
        }
        if (ordersEnabled()) for (var template : templates.values()) template.tick(this);
        // Iterate a stable schedule. A ticker may remove itself, replace another board or add a new one.
        for (var entry : schedule) {
            if (closed || !world.running()) return;
            var board = entry.board;
            var pos = board.getBlockPos();
            if (!DeviceLifetime.live(this, board, pos, entry.state) || boards.get(pos) != board) continue;
            // The native lazy tick deletes an empty board and converts an unbacked restocker to a factory.
            if (board.activePanels() == 0) continue;
            if (!networkReady || board.restocker) {
                for (var panel : board.panels.values()) {
                    panel.waitingForNetwork = true;
                    panel.satisfied = panel.promisedSatisfied = false;
                }
                continue;
            }
            entry.ticker.tick(this, pos, entry.state, board);
        }
    }

    @Override public boolean setBlock(BlockPos pos, BlockState state, int flags, int depth) {
        return setBlock(pos, state, flags);
    }

    // The same physical link changes mode. Keep its BE, channel pair, wires and paid receipt intact.
    boolean setReceiver(BlockPos pos, boolean receiver) {
        if (closed || world.published() || world.running()
                || !(blockEntities.get(pos) instanceof RedstoneLinkBlockEntity link)) return false;
        var state = blocks.get(pos);
        if (state == null || !(state.getBlock() instanceof RedstoneLinkBlock)
                || state.getValue(RedstoneLinkBlock.RECEIVER) == receiver) return false;
        var next = state.setValue(RedstoneLinkBlock.RECEIVER, receiver).setValue(RedstoneLinkBlock.POWERED, false);
        blocks.put(pos.immutable(), next);
        link.setBlockState(next);
        radio.setMode(pos, receiver);
        geometryVersion++;
        return true;
    }

    @Override public boolean setBlock(BlockPos pos, BlockState state, int flags) {
        // This also covers calls through the native board's Level, including previously empty positions.
        if (!isLoaded(pos) || world.published() || world.materials.contains(pos)) return false;
        if (state.is(net.minecraft.world.level.block.Blocks.STRUCTURE_VOID)) return false;
        BlockPos key = pos.immutable();
        BlockState previous = blocks.get(key);
        if (pairing && (previous != null || !(state.getBlock() instanceof FactoryPanelBlock))) return false;
        if (state == previous || state.isAir() && previous == null) return false;
        if (previous == null && !world.restoring() && !grid.fits(pos)) return false;
        boundsDirty = true;
        if (!SectionCells.device(state)) {
            if (previous != null && SectionCells.device(previous)) {
                BlockEntity removed = blockEntities.remove(key);
                renderedBlockEntities.remove(removed);
                detach(key, removed);
                DeviceLifetime.detach(this, removed);
            }
            if (state.isAir()) grid.remove(key);
            else grid.put(key, state);
            geometryVersion++;
            if (blocks.isEmpty() && world.running()) world.pause();
            return true;
        }
        BlockEntity old = blockEntities.get(key);
        super.setBlock(key, state, 0);
        BlockEntity placed = blockEntities.get(key);
        if (Templates.block(state) ? !Templates.entity(placed)
                : state.getBlock() instanceof FactoryPanelBlock ? !(placed instanceof FactoryPanelBlockEntity)
                : !(placed instanceof RedstoneLinkBlockEntity)) {
            // Catnip may log and swallow a failed BE factory. Don't leave a ghost panel behind.
            blockEntities.remove(key);
            renderedBlockEntities.remove(placed);
            if (placed != old) DeviceLifetime.detach(this, placed);
            if (previous == null) blocks.remove(key);
            else blocks.put(key, previous);
            if (old != null) {
                blockEntities.put(key, old);
                renderedBlockEntities.add(old);
            }
            boundsDirty = true;
            return false;
        }
        if (old != placed) {
            detach(key, old);
            DeviceLifetime.detach(this, old);
            if (Templates.entity(placed)) {
                templates.put(key, new Templates.Board(placed));
                orders.add(placed, null);
            }
            if (placed instanceof FactoryPanelBlockEntity board) {
                boards.put(key, board);
                tickers = null;
            }
            if (placed instanceof RedstoneLinkBlockEntity link) radio.attach(link);
        } else if (placed != null) {
            placed.setBlockState(state);
            if (placed instanceof FactoryPanelBlockEntity) tickers = null;
            if (placed instanceof RedstoneLinkBlockEntity && previous.getValue(RedstoneLinkBlock.RECEIVER)
                    != state.getValue(RedstoneLinkBlock.RECEIVER)) radio.setMode(key, state.getValue(RedstoneLinkBlock.RECEIVER));
        }
        geometryVersion++;
        return true;
    }

    private void detach(BlockPos pos, BlockEntity entity) {
        if (entity == null) return;
        if (boards.remove(pos) != null) tickers = null;
        if (templates.remove(pos) != null) orders.remove(pos);
        radio.forget(pos);
        // Avoid native destroy(), which may drop real items. Remove even one-sided stale references.
        for (var board : instruments) for (var panel : board.panels.values()) {
            panel.targetedBy.keySet().removeIf(key -> key.pos().equals(pos));
            panel.targeting.removeIf(key -> key.pos().equals(pos));
            panel.targetedByLinks.remove(pos);
        }
    }

    void refreshBounds() { boundsDirty = true; }
    @Override public BoundingBox getBounds() {
        if (boundsDirty) {
            bounds = grid.bounds();
            boundsDirty = false;
        }
        return bounds;
    }

    @Override public boolean destroyBlock(BlockPos pos, boolean drops, Entity actor, int depth) {
        return removeBlock(pos, false);
    }

    @Override public void removeBlockEntity(BlockPos pos) {
        if (blockEntities.containsKey(pos)) removeBlock(pos, false);
    }

    @Override public void setBlockEntity(BlockEntity entity) {
        throw new UnsupportedOperationException("Factory block entities must be created from local states");
    }

    @Override public boolean addFreshEntity(Entity entity) {
        if (tickingAdditional) additional.rejectEffect();
        return false;
    }

    // Direct Level.explode calls do not need a primed entity. Cancel before explosion simulation.
    static void cancelExplosion(ExplosionEvent.Start event) {
        if (!(event.getLevel() instanceof FactoryLevel local)) return;
        event.setCanceled(true);
        if (local.tickingAdditional) local.additional.rejectEffect();
    }

    @Override public void blockEntityChanged(BlockPos pos) { /* no chunk to dirty */ }

    @Override public ServerLevel getLevel() {
        // SchematicLevel normally hands out the real ServerLevel here. Never use it for virtual positions.
        throw new UnsupportedOperationException("A virtual factory is not a ServerLevel");
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        orders.stop();
        templates.clear();
        radio.close();
        additional.clear(this);
        tickers = null;
        boards.clear();
        for (BlockEntity entity : blockEntities.values()) DeviceLifetime.detach(this, entity);
        blockEntities.clear();
        renderedBlockEntities.clear();
        entities.clear();
        blocks.clear();
        bounds = new BoundingBox(BlockPos.ZERO);
    }
}
