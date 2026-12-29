package dev.factorycontroller;

import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import org.jetbrains.annotations.Nullable;

import com.mojang.logging.LogUtils;
import com.simibubi.create.Create;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBehaviour;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock.PanelSlot;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlockEntity;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelSupportBehaviour;
import com.simibubi.create.content.redstone.link.RedstoneLinkBlock;
import com.simibubi.create.content.schematics.cannon.MaterialChecklist;
import net.createmod.catnip.levelWrappers.SchematicLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/** One persistent layout, owned and accessed exclusively by the server thread. */
public final class FactoryWorld {
    private final Thread owner = Thread.currentThread();
    private Level host;
    private FactoryLevel storage;
    private final UUID frequency;
    final FactoryMaterials materials = new FactoryMaterials();
    private boolean published;
    private boolean restoring;
    boolean restoring() { return restoring; }
    private long time;
    private boolean running;
    private boolean faulted;
    private ResourceKey<Level> radioDimension;
    private BlockPos radioOrigin;

    FactoryWorld(Level host, UUID frequency) {
        if (host.isClientSide || host instanceof SchematicLevel)
            throw new IllegalArgumentException("A factory needs a server-side host, not a client or another schematic");
        this.host = host;
        this.frequency = Objects.requireNonNull(frequency);
    }

    FactoryWorld(Level host, UUID frequency, CompoundTag saved, HolderLookup.Provider registries) {
        this(host, frequency);
        try { restore(saved,registries); }
        catch (RuntimeException | LinkageError failure) { release(); throw failure; }
    }

    private void restore(CompoundTag saved, HolderLookup.Provider registries) {
        if (!saved.contains("GameTime", Tag.TAG_LONG) || saved.contains("Blocks") &&
                (!(saved.get("Blocks") instanceof net.minecraft.nbt.ListTag list) || !list.isEmpty() && list.getElementType() != Tag.TAG_COMPOUND))
            throw new IllegalArgumentException("Malformed factory world");
        time = saved.getLong("GameTime");
        running = saved.getBoolean("Running");
        faulted = saved.getBoolean("Faulted");
        if (running) {
            radioDimension = ResourceKey.create(Registries.DIMENSION, ResourceLocation.parse(saved.getString("RadioDimension")));
            if (!saved.contains("RadioOrigin", Tag.TAG_LONG)) throw new IllegalArgumentException("Missing radio origin");
            radioOrigin = BlockPos.of(saved.getLong("RadioOrigin"));
        }
        var entries = saved.getList("Blocks", Tag.TAG_COMPOUND);
        boolean compact = saved.contains("Sections");
        if (!compact && (saved.contains("PaidSections") || saved.contains("PaidPalette") || saved.contains("CellCount")
                || saved.contains("ReceiptCount")))
            throw new IllegalArgumentException("Missing terrain record");
        if (compact && (!saved.contains("Blocks", Tag.TAG_LIST) || !saved.contains("CellCount", Tag.TAG_INT)
                || !saved.contains("ReceiptCount", Tag.TAG_INT) || saved.getInt("CellCount") <= 256
                || saved.getInt("ReceiptCount") < 0 || saved.getInt("ReceiptCount") > saved.getInt("CellCount")
                || saved.getInt("CellCount") > FactoryImporter.MAX_BLOCKS || entries.size() > saved.getInt("CellCount")))
            throw new IllegalArgumentException("Incomplete compact factory");
        restoring = !compact; // Preserve old API layouts which predate the placement bound.
        var blocks = registries.lookupOrThrow(Registries.BLOCK);
        for (int i = 0; i < entries.size(); i++) {
            var entry = entries.getCompound(i);
            if (!entry.contains("Pos", Tag.TAG_LONG)) throw new IllegalArgumentException("Missing virtual position");
            var pos = BlockPos.of(entry.getLong("Pos"));
            var state = NbtUtils.readBlockState(blocks, entry.getCompound("State"));
            FactoryRadio.validateMode(state, entry.getCompound("State"));
            // 0.8.3 treated template boards as static scenery. Never invent active slots or refunds.
            boolean oldShell = !compact && Templates.block(state) && !entry.contains("Template") && !entry.contains("OrderAddress")
                    && !entry.contains("PaidGaugeSlots") && !entry.contains("Board") && !entry.contains("Link");
            if (!oldShell && (Templates.block(state) != entry.contains("Template", Tag.TAG_COMPOUND)
                    || Templates.block(state) != entry.contains("OrderAddress", Tag.TAG_LONG)))
                throw new IllegalArgumentException("Missing or unexpected template data");
            if (compact && (!SectionCells.device(state) || entry.contains("PaidMaterials") || entry.contains("PaidGaugeSlots")
                    || !NbtUtils.writeBlockState(state).equals(entry.getCompound("State"))))
                throw new IllegalArgumentException("Mixed compact and legacy factory records");
            // State-only entries must never acquire device data or slot refunds on reload.
            if (!SectionCells.device(state) && (entry.contains("Board") || entry.contains("Link") || entry.contains("PaidGaugeSlots")))
                throw new IllegalArgumentException("Unexpected device data on static block");
            if (state.isAir() || !getBlockState(pos).isAir() || !setBlock(pos, state))
                throw new IllegalArgumentException("Unknown, unsupported or duplicate virtual block at " + pos);
            if (state.getBlock() instanceof RedstoneLinkBlock) {
                if (!entry.contains("Link", Tag.TAG_COMPOUND)) throw new IllegalArgumentException("Missing radio data");
                storage.radio.restore(pos, state.getValue(RedstoneLinkBlock.RECEIVER), entry.getCompound("Link"), registries);
            } else if (oldShell) {
                // Keep the new entity inactive until a fresh import supplies its configuration.
            } else if (Templates.block(state)) {
                var board = templateAt(pos);
                storage.orders.remove(pos);
                storage.orders.add(board.entity, BlockPos.of(entry.getLong("OrderAddress")));
                board.read(entry.getCompound("Template"), frequency, registries);
            } else if (SectionCells.device(state)) {
                if (!entry.contains("Board", Tag.TAG_COMPOUND)) throw new IllegalArgumentException("Missing gauge data");
                PanelDevices.restore(this, pos, entry.getCompound("Board"), registries);
            }
            materials.load(pos, entry, registries);
        }
        restoring = false;
        if (!templates().isEmpty() && !TemplateEdit.validChains(this)) throw new IllegalArgumentException("Invalid template chain");
        if (compact) {
            if (storage == null) storage = new FactoryLevel(host, this);
            storage.grid.restoreTerrain(storage, saved, registries);
            if (storage.grid.size() != saved.getInt("CellCount"))
                throw new IllegalArgumentException("Truncated factory terrain");
            materials.load(saved,this,registries);
            if (materials.receiptCount() != saved.getInt("ReceiptCount"))
                throw new IllegalArgumentException("Truncated factory receipts");
        }
        // A missing receiver is not an unpowered receiver: resuming could bypass an interlock.
        for (var board : boards()) for (var panel : board.panels.values()) {
            if (!storage.radio.positions().containsAll(panel.targetedByLinks.keySet()))
                throw new IllegalArgumentException("Missing wired redstone channel at " + board.getBlockPos());
        }
        if (!GaugeEditor.reindex(this).isEmpty()) throw new IllegalArgumentException("Invalid redstone support index");
    }

    /** Take the snapshot here, not in an asynchronous disk writer. Identity lives in the server index. */
    public CompoundTag save(HolderLookup.Provider registries) {
        checkOpen();
        var saved = new CompoundTag();
        saved.putLong("GameTime", time);
        saved.putBoolean("Running", running);
        if (faulted) saved.putBoolean("Faulted", true);
        if (running) {
            saved.putString("RadioDimension", radioDimension.location().toString());
            saved.putLong("RadioOrigin", radioOrigin.asLong());
        }
        if (storage != null) {
            boolean compact = storage.grid.size() > 256 && storage.grid.withinBounds();
            saved.put("Blocks", storage.saveBlocks(registries,compact));
            if (compact) {
                saved.putInt("CellCount", storage.grid.size());
                saved.putInt("ReceiptCount", materials.receiptCount());
                saved.put("Sections",storage.grid.saveSections());
                materials.save(saved,registries);
            }
        }
        return saved;
    }

    FactoryWorld copyForEdit(HolderLookup.Provider registries) {
        checkOpen();
        if (running) throw new IllegalStateException("Cannot edit a running factory");
        var tag = new CompoundTag();
        tag.putLong("GameTime",time);
        tag.putBoolean("Faulted",faulted);
        if (storage != null) tag.put("Blocks",storage.saveBlocks(registries,true));
        var copy = new FactoryWorld(host,frequency,tag,registries);
        try {
            if (storage != null) {
                if (copy.storage == null) copy.storage = new FactoryLevel(host,copy);
                copy.storage.grid.shareTerrainFrom(storage.grid);
                copy.storage.refreshBounds();
            }
            copy.materials.copyFrom(materials);
            return copy;
        } catch (RuntimeException | LinkageError failure) { copy.release(); throw failure; }
    }

    java.util.Map<BlockPos,BlockState[]> terrain() {
        checkOpen();
        return storage == null ? java.util.Map.of() : storage.grid.terrain();
    }
    boolean fits(BlockPos pos) { checkOpen(); return storage == null || storage.grid.fits(pos); }
    Set<BlockPos> positionsView() { checkOpen(); return storage == null ? Set.of() : storage.getAllPositions(); }

    private void checkOpen() {
        if (host == null) throw new IllegalStateException("Factory layout has been unloaded");
        if (Thread.currentThread() != owner) throw new IllegalStateException("Not the factory's server thread");
    }

    public boolean isClosed() { return host == null; }
    boolean published() { return published; }
    void publish() { checkOpen(); published = true; }
    public long gameTime() { checkOpen(); return time; }
    public UUID frequency() { checkOpen(); return frequency; }
    public boolean running() { checkOpen(); return running; }
    boolean faulted() { return faulted; }
    long geometryVersion() { return storage == null ? 0 : storage.geometryVersion; }
    boolean hasBlocks() { return storage != null && !storage.getAllPositions().isEmpty(); }
    Set<BlockPos> linkPositions() { return storage == null ? Set.of() : storage.radio.positions(); }
    @Nullable FactoryPanelSupportBehaviour supportAt(BlockPos pos) {
        checkOpen();
        return storage == null ? null : FactoryPanelBehaviour.linkAt(storage, new FactoryPanelPosition(pos, PanelSlot.TOP_LEFT));
    }

    BlockState previewState(BlockPos pos) {
        var state = getBlockState(pos);
        return state.getBlock() instanceof RedstoneLinkBlock
                ? state.setValue(RedstoneLinkBlock.POWERED, storage.radio.powered(pos)) : state;
    }
    Collection<FactoryPanelBlockEntity> boards() {
        checkOpen();
        return storage == null ? List.of() : storage.instruments;
    }

    void restoreBoard(BlockPos pos, CompoundTag tag, HolderLookup.Provider registries) {
        checkOpen();
        if (storage == null) throw new IllegalArgumentException("No board at " + pos);
        storage.restoreBoard(pos, tag, registries);
    }

    boolean configureLink(BlockPos pos, ItemStack first, ItemStack last) {
        var state = getBlockState(pos);
        if (published || !(state.getBlock() instanceof RedstoneLinkBlock)) return false;
        storage.radio.configure(pos, state.getValue(RedstoneLinkBlock.RECEIVER), first, last);
        return true;
    }

    ItemStack channel(BlockPos pos, int index) {
        checkOpen();
        if (index < 0 || index > 1) throw new IllegalArgumentException("Unknown frequency slot");
        return storage == null || !storage.radio.positions().contains(pos) ? ItemStack.EMPTY : storage.radio.channel(pos, index);
    }

    boolean setReceiver(BlockPos pos, boolean receiver) {
        checkOpen();
        return !published && !running && storage != null && storage.setReceiver(pos, receiver);
    }

    // Only the real radio's range needs a location. No terminal, player or chunk is retained.
    void start(ResourceKey<Level> dimension, BlockPos origin) {
        checkOpen();
        radioDimension = dimension;
        radioOrigin = origin.immutable();
        faulted = false;
        running = true;
    }

    void pause() {
        checkOpen();
        running = false;
        if (storage != null) storage.orders.stop();
        if (storage != null) storage.radio.stop();
        // Only release stock interlocks. LogicPanelBehaviour stores its inverted output in this field.
        for (var board : boards()) for (var panel : board.panels.values())
            if (!PanelDevices.custom(panel)) panel.redstonePowered = false;
    }

    public Set<BlockPos> positions() {
        checkOpen();
        return storage == null ? Set.of() : Set.copyOf(storage.getAllPositions());
    }

    /** Detached native checklist. Rebuild on demand so slot changes and legacy layouts are reflected. */
    public MaterialChecklist materialChecklist() { return price(null).checklist(); }

    FactoryMaterials.Scan scan(boolean verify) {
        checkOpen();
        return new FactoryMaterials.Scan(this, storage, verify);
    }

    FactoryMaterials.Bill price(BlockPos only) {
        checkOpen();
        return FactoryMaterials.price(storage, only == null ? positionsView() : List.of(only), only);
    }

    public BlockState getBlockState(BlockPos pos) {
        checkOpen();
        return storage == null ? Blocks.AIR.defaultBlockState() : storage.getBlockState(pos);
    }

    /** Staging only. Live layouts are replaced through LayoutBook after payment, never mutated in place. */
    public boolean setBlock(BlockPos pos, BlockState state) {
        checkOpen();
        if (published) return false;
        if (storage == null) {
            if (state.isAir()) return false;
            storage = new FactoryLevel(host, this);
        }
        return storage.setBlock(pos, state, 0);
    }

    public boolean removeBlock(BlockPos pos) { return setBlock(pos, Blocks.AIR.defaultBlockState()); }

    /** The native BE owns the four native slots. Its block ticker runs locally, not in a real chunk. */
    @Nullable public FactoryPanelBlockEntity boardAt(BlockPos pos) {
        checkOpen();
        return storage != null && storage.getBlockEntity(pos) instanceof FactoryPanelBlockEntity board ? board : null;
    }

    boolean owns(BlockPos pos, net.minecraft.world.level.block.entity.BlockEntity entity) {
        checkOpen();
        return storage != null && DeviceLifetime.live(storage, entity, pos, storage.getBlockState(pos))
                && storage.getBlockEntity(pos) == entity;
    }

    Templates.Board templateAt(BlockPos pos) { return storage == null ? null : storage.templates.get(pos); }
    Collection<Templates.Board> templates() { return storage == null ? List.of() : storage.templates.values(); }
    int activePanels() {
        return boards().stream().mapToInt(b -> b.activePanels()).sum() + templates().stream().mapToInt(b -> Integer.bitCount(b.mask())).sum();
    }

    ResourceLocation deviceType(BlockPos pos) {
        checkOpen();
        var entity = Objects.requireNonNull(storage.getBlockEntity(pos));
        return Objects.requireNonNull(net.minecraft.core.registries.BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(entity.getType()));
    }

    public boolean enablePanel(FactoryPanelPosition position) {
        FactoryPanelBlockEntity board = boardAt(position.pos());
        return board != null && !materials.contains(position.pos())
                && PanelDevices.add(this, board, position.slot(), net.minecraft.world.item.ItemStack.EMPTY);
    }

    /** Use a position, not a connection's cached weak reference, so a lookup cannot cross layouts. */
    @Nullable public FactoryPanelBehaviour panelAt(FactoryPanelPosition position) {
        checkOpen();
        return storage == null ? null : FactoryPanelBehaviour.at(storage, position);
    }

    void tick() {
        checkOpen();
        time++;
        if (!running || storage == null || !(host instanceof ServerLevel server)) return;
        try {
            storage.tickAdditional();
            var radio = storage.radio;
            radio.receive(boards(), Create.REDSTONE_LINK_NETWORK_HANDLER::hasAnyLoadedPower);
            storage.tickGauges(FactoryLogistics.ready(this, server));
            if (running) radio.publish(boards(), server.getServer().getLevel(radioDimension), radioOrigin);
        } catch (RuntimeException | LinkageError error) {
            // Isolate exceptions to this layout. Normal partial dispatch remains Create's decision.
            faulted = true;
            pause();
            LogUtils.getLogger().error("Paused virtual factory after execution failure", error);
        }
    }

    void release() {
        if (isClosed()) return;
        checkOpen();
        if (storage != null) storage.close();
        storage = null;
        host = null;
    }
}
