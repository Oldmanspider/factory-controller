package dev.factorycontroller;

import java.util.List;
import java.util.UUID;

import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBehaviour;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock.PanelSlot;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlockEntity;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlockItem;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelConnection;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition;
import com.simibubi.create.content.logistics.packagerLink.LogisticallyLinkedBehaviour;
import com.simibubi.create.api.schematic.requirement.SchematicRequirementRegistries;
import com.simibubi.create.content.schematics.requirement.ItemRequirement;
import net.minecraft.core.BlockPos;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

/** A real Catnip SchematicLevel wrapped around a test Level that fails on host block or chunk access. */
@SuppressWarnings("deprecation")
final class FactoryWorldCheck {
    private static BlockEntityType<TestBoard> boardType;
    static FactoryPanelBlockItem addonItem;

    // Keep Create's own addBehaviours(), indexing and tick(). Only the advancement catalogue is stubbed.
    static final class TestBoard extends FactoryPanelBlockEntity {
        int ticks, initializations, lazy;
        Runnable onTick;
        TestBoard(BlockPos pos, BlockState state) { super(boardType, pos, state); }
        @Override public void initialize() { initializations++; super.initialize(); }
        // The board's support-block check needs Registrate's AllBlocks; count lazy callbacks instead.
        @Override public void lazyTick() {
            lazy++;
            if (activePanels() == 0) throw new AssertionError("Ticked incomplete gauge");
        }
        @Override public void tick() {
            ticks++;
            super.tick();
            if (onTick != null) onTick.run();
        }
        @Override public void remove() { throw new AssertionError("No native disconnection on disposal"); }
        @Override public void destroy() { throw new AssertionError("No drops on disposal"); }
    }

    private static BlockState testBoard() {
        ((MappedRegistry<?>) BuiltInRegistries.BLOCK).unfreeze();
        ((MappedRegistry<?>) BuiltInRegistries.BLOCK_ENTITY_TYPE).unfreeze();
        FactoryPanelBlock gauge = new FactoryPanelBlock(Block.Properties.of()) {
            @Override public BlockEntityType<? extends FactoryPanelBlockEntity> getBlockEntityType() { return boardType; }
        };
        Registry.register(BuiltInRegistries.BLOCK, "create:factory_gauge", gauge);
        // A subtype with its own item sharing the parent entity's default schematic requirement.
        FactoryPanelBlock addon = Registry.register(BuiltInRegistries.BLOCK, "test:addon_panel", new FactoryPanelBlock(Block.Properties.of()) {
            @Override public BlockEntityType<? extends FactoryPanelBlockEntity> getBlockEntityType() { return boardType; }
        });
        ((MappedRegistry<?>) BuiltInRegistries.ITEM).unfreeze();
        addonItem = Registry.register(BuiltInRegistries.ITEM, "test:addon_panel", new FactoryPanelBlockItem(addon, new Item.Properties()));
        addonItem.registerBlocks(Item.BY_BLOCK, addonItem);
        BuiltInRegistries.ITEM.freeze();
        boardType = BlockEntityType.Builder.of(TestBoard::new, gauge, addon).build(null);
        Registry.register(BuiltInRegistries.BLOCK_ENTITY_TYPE, "create:factory_panel", boardType);
        // Standalone Registrate has no AllBlocks.FACTORY_GAUGE item. Test the native extension point.
        SchematicRequirementRegistries.BLOCK_ENTITIES.register(boardType, (be, state) -> {
            int count = ((FactoryPanelBlockEntity) be).activePanels();
            return count == 0 ? ItemRequirement.NONE : new ItemRequirement(ItemRequirement.ItemUseType.CONSUME,
                    new ItemStack(Items.COMPARATOR, count));
        });
        BuiltInRegistries.BLOCK.freeze();
        BuiltInRegistries.BLOCK_ENTITY_TYPE.freeze();
        PanelDevices.install(new PanelCatalog.Builder(), null);
        return gauge.defaultBlockState();
    }

    static void run(RegistryAccess registries, Item schematic) {
        var host = new TestHost();
        var frequency = UUID.randomUUID();
        try {
            new FactoryWorld(new TestHost(true), frequency);
            throw new AssertionError("Accepted a client host");
        } catch (IllegalArgumentException expected) { }

        FactoryLevel raw = new FactoryLevel(host, new FactoryWorld(host, frequency));
        assert !raw.isClientSide && raw.players().isEmpty() && raw.getEntityList().isEmpty();
        assert raw.getBlockState(BlockPos.ZERO.below()).isAir();
        assert raw.setBlock(BlockPos.ZERO, Blocks.STONE.defaultBlockState(), 3, 16);
        assert raw.getBlockState(BlockPos.ZERO).is(Blocks.STONE);
        assert raw.destroyBlock(BlockPos.ZERO, true, null, 32);
        assert raw.getAllPositions().isEmpty() && !raw.addFreshEntity(null);
        raw.scheduleTick(BlockPos.ZERO, Blocks.STONE, 1);
        assert !raw.getBlockTicks().hasScheduledTick(BlockPos.ZERO, Blocks.STONE);
        try {
            raw.getLevel();
            throw new AssertionError("Returned a host ServerLevel");
        } catch (UnsupportedOperationException expected) { }
        raw.close();
        assert !raw.setBlock(BlockPos.ZERO, Blocks.STONE.defaultBlockState(), 0);
        VirtualTickerCheck.run();

        var controller = new FactoryControllerBlockEntity(BlockPos.ZERO, Blocks.BARREL.defaultBlockState());
        var data = new FactoryNetworks(host);
        controller.getBehaviour(LogisticallyLinkedBehaviour.TYPE).freqId = frequency;
        var book = data.book(controller.frequency());
        var left = new LayoutBook.Layout();
        var right = new LayoutBook.Layout();
        left.setStackInSlot(0, new ItemStack(schematic));
        right.setStackInSlot(0, new ItemStack(schematic));
        book.keep(left);
        book.keep(right);
        assert book.size() == 2;
        data.tick();
        var liveA = book.world(0);
        var liveB = book.world(1);
        assert liveA != liveB && liveA == book.world(0);
        long version = left.contentVersion();
        var stamp = new PanelSession(4, 9, version, liveA, liveA.geometryVersion());
        assert stamp.current(left, 4, 9, version) && !stamp.current(right, 4, 9, version);
        assert !stamp.current(left, 5, 9, version) && !stamp.current(left, 4, 10, version);
        assert !stamp.current(left, 4, 9, version + 1);
        assert !new PanelSession(4, 9, version, liveA, liveA.geometryVersion() + 1).current(left, 4, 9, version);
        System.out.println("PASS: preview session rejects wrong menu, stream, revision, geometry and same-frequency layout");
        assert liveA.gameTime() == 1 && liveB.gameTime() == 1 && liveA.positions().isEmpty() && liveB.positions().isEmpty();
        assert !liveA.setBlock(BlockPos.ZERO, Blocks.STONE.defaultBlockState());
        book.move(right, 0);
        book.rename(left, "展示");
        left.extractItem(0, 1, false);
        assert liveA == book.world(1) && liveB == book.world(0);
        data.tick();
        assert liveA.gameTime() == 2 && liveB.gameTime() == 2;
        var a = new FactoryWorld(host, frequency, liveA.save(registries), registries);
        var b = new FactoryWorld(host, frequency, liveB.save(registries), registries);
        var cursor = new BlockPos.MutableBlockPos(-2, 8, 22);
        var pos = cursor.immutable();
        assert a.setBlock(cursor, Blocks.STONE.defaultBlockState());
        cursor.move(1, 0, 0);
        assert a.getBlockState(pos).is(Blocks.STONE) && b.getBlockState(pos).isAir();
        assert a.getBlockState(cursor).isAir() && a.positions().equals(java.util.Set.of(pos));
        assert a.setBlock(pos, Blocks.BARREL.defaultBlockState());
        assert a.getBlockState(pos).is(Blocks.BARREL) && a.boardAt(pos) == null;
        assert a.setBlock(pos, Blocks.COMMAND_BLOCK.defaultBlockState());
        assert a.getBlockState(pos).is(Blocks.COMMAND_BLOCK) && a.boardAt(pos) == null;
        assert a.setBlock(pos, Blocks.STONE.defaultBlockState());
        assert !a.setBlock(new BlockPos(0, host.getMaxBuildHeight(), 0), Blocks.STONE.defaultBlockState());
        assert b.setBlock(pos, Blocks.REDSTONE_LAMP.defaultBlockState().setValue(BlockStateProperties.LIT, true));
        assert b.getBlockState(pos).getValue(BlockStateProperties.LIT);
        System.out.println("PASS: Catnip level, no host blocks/chunks, two same-frequency layouts, local clock, reorder and removal");

        BlockState gauge = testBoard();
        PanelCatalogCheck.run(gauge);
        BoardDataCheck.run(registries, gauge);
        FactoryFeatureCheck.registerStates(gauge, Blocks.DIRT.defaultBlockState());
        FactoryLogisticsCheck.run(registries, gauge);
        FactoryImporterCheck.run(registries, schematic, gauge);
        FactoryFeatureCheck.run(registries, gauge, FactoryImporterCheck.link());
        MaterialCheck.run(registries, schematic, gauge);
        var radioState = FactoryImporterCheck.link();
        SnapshotCheck.run(registries, gauge, radioState);
        ClientLevelCheck.run(registries, gauge, radioState);
        FactoryStorageCheck.run(registries, gauge, radioState);
        PreviewSectionsCheck.run(registries, gauge, radioState);
        PreviewStreamCheck.run(registries, gauge, radioState, schematic);
        NativeRadioCheck.run(registries, gauge, radioState);
        AddonCheck.run(registries, gauge, radioState);
        GaugeEditCheck.run(registries, gauge, radioState, schematic);
        GaugeUiCheck.run(gauge, radioState);
        MaterialPlanCheck.run(registries, gauge, radioState);
        EditorProtocolCheck.run(registries, schematic);
        assert a.setBlock(pos, gauge);
        var board = a.boardAt(pos);
        assert board != null && board.getLevel() instanceof FactoryLevel && board.panels.size() == 4;
        var localLevel = board.getLevel();
        assert b.boardAt(pos) == null;
        assert board.panels.values().stream().allMatch(p -> frequency.equals(p.network));
        var slot = PanelSlot.values()[0];
        var key = new FactoryPanelPosition(pos, slot);
        assert a.panelAt(key) == null;
        assert a.enablePanel(key) && !a.enablePanel(key) && !b.enablePanel(key);
        assert a.panelAt(key) == board.panels.get(slot) && b.panelAt(key) == null;
        var link = new FactoryPanelConnection(key, 1);
        assert FactoryPanelBehaviour.at(board.getLevel(), link) == a.panelAt(key);
        assert a.enablePanel(new FactoryPanelPosition(pos, PanelSlot.values()[1]));
        assert board.activePanels() == 2;
        assert a.setBlock(pos.above(), gauge) && a.boardAt(pos.above()) != board;
        var secondBoard = a.boardAt(pos.above());
        assert b.setBlock(pos, gauge) && b.enablePanel(key);
        assert a.panelAt(key) != b.panelAt(key);
        var powered = gauge.cycle(BlockStateProperties.POWERED);
        assert a.setBlock(pos, powered) && a.boardAt(pos) == board && board.getBlockState() == powered;
        assert board.panels.values().stream().allMatch(p -> frequency.equals(p.network));
        assert secondBoard.panels.values().stream().allMatch(p -> frequency.equals(p.network));
        assert a.removeBlock(pos) && board.isRemoved() && a.boardAt(pos) == null && a.panelAt(key) == null;
        assert !board.hasLevel() && FactoryPanelBehaviour.at(localLevel, link) == null;
        assert b.panelAt(key) != null && a.boardAt(pos.above()) == secondBoard;
        assert a.setBlock(pos, gauge) && board != a.boardAt(pos);
        assert a.enablePanel(key) && FactoryPanelBehaviour.at(localLevel, link) == a.panelAt(key);
        assert a.setBlock(pos.below(), Blocks.REDSTONE_LAMP.defaultBlockState().setValue(BlockStateProperties.LIT, true));
        var supplies = new net.neoforged.neoforge.items.ItemStackHandler(2);
        supplies.setStackInSlot(0, new ItemStack(Items.COMPARATOR, 2));
        supplies.setStackInSlot(1, new ItemStack(Items.REDSTONE_LAMP));
        assert book.install(left, a, () -> List.of(supplies)).isEmpty();
        assert book.install(right, b, () -> List.of(supplies)).isEmpty();
        assert liveA.isClosed() && liveB.isClosed() && !a.enablePanel(new FactoryPanelPosition(pos, PanelSlot.values()[1]));
        assert !localLevel.setBlock(pos.east(), Blocks.STONE.defaultBlockState(), 3);
        var newFrequency = UUID.randomUUID();
        controller.getBehaviour(LogisticallyLinkedBehaviour.TYPE).freqId = newFrequency;
        var different = data.book(controller.frequency());
        assert different != book && different.size() == 0;
        for (int i = 0; i < 50; i++) data.tick();
        assert a.gameTime() == 52 && frequency.equals(a.frequency());
        assert localLevel.getGameTime() == a.gameTime();
        System.out.println("PASS: native panel addressing, all four slot frequencies, state replacement, no paused ticks or drops");

        controller.getBehaviour(LogisticallyLinkedBehaviour.TYPE).freqId = frequency;
        var peer = new FactoryControllerBlockEntity(pos, Blocks.BARREL.defaultBlockState());
        peer.getBehaviour(LogisticallyLinkedBehaviour.TYPE).freqId = frequency;
        assert data.book(peer.frequency()).world(1) == a && data.book(controller.frequency()).world(1) == a;
        data.tick();
        assert a.gameTime() == 53; // two terminals must never cause two steps
        controller.onChunkUnloaded();
        controller.setRemoved();
        controller.invalidate();
        data.tick();
        assert a.gameTime() == 54 && !a.isClosed() && !b.isClosed();
        peer.setLevel(host);
        peer.destroy();
        peer.setRemoved();
        for (int i = 0; i < 200; i++) data.tick();
        assert a.gameTime() == 254 && b.gameTime() == 254 && data.book(frequency).world(1) == a;
        assert right.getStackInSlot(0).is(schematic) && !secondBoard.isRemoved();
        System.out.println("PASS: one server step for two terminals, zero terminals after unload and mining, no slot refund on mining");

        var panel = a.panelAt(key);
        panel.recipeAddress = "装配工厂";
        panel.recipeOutput = 13;
        panel.activeCraftingArrangement = List.of(new ItemStack(Items.STONE));
        panel.targetedBy.put(key, new FactoryPanelConnection(key, 4));
        a.boardAt(pos).restocker = true;
        var saved = data.save(new CompoundTag(), registries);
        panel.recipeAddress = "mutated after snapshot";
        panel.activeCraftingArrangement.getFirst().shrink(1);
        data.stop();
        assert a.isClosed() && b.isClosed() && secondBoard.isRemoved() && !secondBoard.hasLevel();
        var restored = FactoryNetworks.load(new TestHost(), saved, registries);
        restored.tick(); // before a terminal reconnects
        var remote = restored.book(frequency);
        var reloaded = remote.world(1);
        assert remote.size() == 2 && remote.entries().get(0).getStackInSlot(0).is(schematic);
        assert reloaded.gameTime() == 255 && reloaded.getBlockState(pos.below()).getValue(BlockStateProperties.LIT);
        assert reloaded.boardAt(pos).restocker && reloaded.boardAt(pos).activePanels() == 1;
        assert reloaded.boardAt(pos).panels.values().stream().allMatch(p -> frequency.equals(p.network));
        var loadedPanel = reloaded.panelAt(key);
        assert loadedPanel.recipeAddress.equals("装配工厂") && loadedPanel.recipeOutput == 13;
        assert loadedPanel.targetedBy.get(key).amount == 4 && loadedPanel.activeCraftingArrangement.getFirst().is(Items.STONE);
        var other = remote.world(0);
        assert remote.remove(remote.entries().get(1), () -> List.of(supplies),
                paper -> { throw new AssertionError("Duplicated an empty slot"); }).isEmpty();
        assert reloaded.isClosed() && !other.isClosed();
        restored.tick();
        assert other.gameTime() == 256 && remote.size() == 1;
        try {
            reloaded.getBlockState(pos);
            throw new AssertionError("Stale handle remained live");
        } catch (IllegalStateException expected) { }
        restored.stop();
        System.out.println("PASS: server restart without terminals, native board, recipe, connection and clock restored; deletion releases only its row");
    }
}
