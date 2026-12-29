package dev.factorycontroller;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.GZIPOutputStream;

import com.simibubi.create.AllDataComponents;
import com.simibubi.create.api.schematic.requirement.SpecialBlockItemRequirement;
import com.simibubi.create.content.schematics.requirement.ItemRequirement;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBehaviour;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock.PanelSlot;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition;
import com.simibubi.create.content.redstone.link.RedstoneLinkBlock;
import com.simibubi.create.content.redstone.link.RedstoneLinkBlockEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;

/** Disposable-JVM regression checks. Invoked after FactoryWorldCheck has registered its native test gauge. */
@SuppressWarnings("deprecation")
final class FactoryImporterCheck {
    private static final BlockPos START = new BlockPos(-1234, 72, 9876);
    private static final String OWNER = "Owner_1", NAME = "仪表 A.nbt";
    private static BlockEntityType<RedstoneLinkBlockEntity> linkType;
    private static BlockState link;
    private final TestHost host = new TestHost();
    private final UUID frequency = UUID.randomUUID();
    private final RegistryAccess registries;
    private final ItemStack paper;
    private final Path uploads, file;

    static BlockState link() { return link; }

    // A mod may reject a block that has a real item. Do not second-guess its requirement.
    private static final class InvalidMaterialBlock extends Block implements SpecialBlockItemRequirement {
        InvalidMaterialBlock() { super(Properties.of()); }
        @Override public ItemRequirement getRequiredItems(BlockState state, net.minecraft.world.level.block.entity.BlockEntity entity) {
            return ItemRequirement.INVALID;
        }
    }

    private static void registerLink() {
        ((MappedRegistry<?>) BuiltInRegistries.BLOCK).unfreeze();
        ((MappedRegistry<?>) BuiltInRegistries.ITEM).unfreeze();
        ((MappedRegistry<?>) BuiltInRegistries.BLOCK_ENTITY_TYPE).unfreeze();
        RedstoneLinkBlock block = new RedstoneLinkBlock(Block.Properties.of()) {
            @Override public BlockEntityType<? extends RedstoneLinkBlockEntity> getBlockEntityType() { return linkType; }
        };
        Registry.register(BuiltInRegistries.BLOCK, "create:redstone_link", block);
        // Device routing depends on the contract, not a specific block registry key.
        var foreignGauge = Registry.register(BuiltInRegistries.BLOCK, "test:factory_gauge",
                new FactoryPanelBlock(Block.Properties.of()) {});
        var foreignLink = Registry.register(BuiltInRegistries.BLOCK, "test:redstone_link",
                new RedstoneLinkBlock(Block.Properties.of()) {});
        assert SectionCells.device(foreignGauge.defaultBlockState());
        assert SectionCells.device(foreignLink.defaultBlockState());
        var item = Registry.register(BuiltInRegistries.ITEM, "create:redstone_link",
                new net.minecraft.world.item.BlockItem(block, new Item.Properties()));
        item.registerBlocks(Item.BY_BLOCK, item);
        var invalid = Registry.register(BuiltInRegistries.BLOCK, "test:invalid_material", new InvalidMaterialBlock());
        var invalidItem = Registry.register(BuiltInRegistries.ITEM, "test:invalid_material",
                new net.minecraft.world.item.BlockItem(invalid, new Item.Properties()));
        invalidItem.registerBlocks(Item.BY_BLOCK, invalidItem);
        assert invalid.asItem() == invalidItem;
        linkType = BlockEntityType.Builder.of((pos, state) -> new RedstoneLinkBlockEntity(linkType, pos, state), block).build(null);
        Registry.register(BuiltInRegistries.BLOCK_ENTITY_TYPE, "create:redstone_link", linkType);
        BuiltInRegistries.BLOCK.freeze();
        BuiltInRegistries.ITEM.freeze();
        BuiltInRegistries.BLOCK_ENTITY_TYPE.freeze();
        link = block.defaultBlockState();
    }

    static void run(RegistryAccess registries, Item schematic, BlockState gauge) {
        try {
            registerLink();
            FactoryFeatureCheck.registerStates(gauge, link);
            var check = new FactoryImporterCheck(registries, schematic);
            check.graph(gauge);
            check.radio(gauge);
            check.limits();
            check.filteredBoundary();
            check.fullCube();
            Files.delete(check.file);
            Files.delete(check.file.getParent());
            Files.delete(check.uploads);
        } catch (Exception error) {
            throw new AssertionError(error);
        }
    }

    private FactoryImporterCheck(RegistryAccess registries, Item schematic) throws IOException {
        this.registries = registries;
        uploads = Files.createTempDirectory(Path.of(".").toAbsolutePath().normalize(), "import-");
        file = Files.createDirectory(uploads.resolve(OWNER)).resolve(NAME);
        paper = new ItemStack(schematic);
        paper.set(AllDataComponents.SCHEMATIC_OWNER, OWNER);
        paper.set(AllDataComponents.SCHEMATIC_FILE, NAME);
    }

    private FactoryImporter.Result load() {
        return FactoryImporter.load(host, frequency, paper, OWNER, registries, uploads);
    }

    private void reject(String error) {
        var result = load();
        assert result.world() == null && error.equals(result.error()) : result;
    }

    private FactoryWorld importFile(CompoundTag structure, int count, int panels, int links) throws IOException {
        NbtIo.writeCompressed(structure, file);
        byte[] before = Files.readAllBytes(file);
        var result = load();
        assert result.world() != null && result.error().isEmpty() : result;
        assert result.blocks() == count && result.panels() == panels && result.links() == links : result;
        assert Arrays.equals(before, Files.readAllBytes(file));
        assert paper.getCount() == 1 && NAME.equals(paper.get(AllDataComponents.SCHEMATIC_FILE));
        assert !result.world().running() && result.world().gameTime() == 0;
        return result.world();
    }

    private static FactoryPanelPosition pos(BlockPos pos) { return new FactoryPanelPosition(pos, PanelSlot.TOP_LEFT); }

    private static CompoundTag export(FactoryWorld source, int width) {
        // Same native fillFromWorld / save sequence as SchematicExport.
        var template = new StructureTemplate();
        template.fillFromWorld(source.boardAt(START).getLevel(), START, new BlockPos(width, 1, 1), false, Blocks.AIR);
        var root = template.save(new CompoundTag());
        for (Tag value : root.getList("blocks", Tag.TAG_COMPOUND)) {
            var data = ((CompoundTag) value).getCompound("nbt");
            assert !data.contains("x") && !data.contains("ExportOrigin");
            if (data.contains("top_left")) assert "create:factory_panel".equals(data.getString("id"));
        }
        return root;
    }

    private static CompoundTag data(CompoundTag root, int x) {
        for (Tag value : root.getList("blocks", Tag.TAG_COMPOUND)) {
            CompoundTag entry = (CompoundTag) value;
            if (entry.getList("pos", Tag.TAG_INT).getInt(0) == x) return entry.getCompound("nbt");
        }
        throw new AssertionError("No block at " + x);
    }

    private void graph(BlockState gauge) throws Exception {
        var source = new FactoryWorld(host, UUID.randomUUID());
        var a = pos(START);
        var b = pos(START.east());
        var c = new FactoryPanelPosition(START.east(), PanelSlot.BOTTOM_RIGHT);
        assert source.setBlock(a.pos(), gauge) && source.setBlock(b.pos(), gauge);
        assert source.setBlock(START.east(2), Blocks.STONE.defaultBlockState());
        assert source.enablePanel(a) && source.enablePanel(b) && source.enablePanel(c);
        var first = source.panelAt(a);
        var second = source.panelAt(b);
        var third = source.panelAt(c);
        var wood = new ItemStack(Items.OAK_PLANKS);
        wood.set(DataComponents.CUSTOM_NAME, Component.literal("Special"));
        assert first.setFilter(wood) && second.setFilter(new ItemStack(Items.STICK)) && third.setFilter(new ItemStack(Items.STONE));
        first.addConnection(b);
        second.addConnection(a);
        third.addConnection(b);
        second.targetedBy.get(a).amount = 2;
        second.targetedBy.get(a).arrowBendMode = 3;
        second.recipeAddress = "装配";
        second.recipeOutput = 4;
        second.count = 17;
        second.upTo = true;
        second.promiseClearingInterval = 10;
        second.activeCraftingArrangement = List.of(wood, ItemStack.EMPTY, ItemStack.EMPTY, wood,
                ItemStack.EMPTY, ItemStack.EMPTY, ItemStack.EMPTY, ItemStack.EMPTY, ItemStack.EMPTY);
        second.satisfied = second.promisedSatisfied = second.waitingForNetwork = second.redstonePowered = true;
        var root = export(source, 3);
        source.release();
        var raw = data(root, 1).getCompound("top_left");
        assert raw.getList("Craft", Tag.TAG_COMPOUND).size() == 9 && raw.hasUUID("Freq");
        raw.putInt("LastLevel", 99);
        raw.putInt("LastPromised", 42);
        raw.putInt("Timer", 12000);
        raw.putString("Promises", "not a queue");
        var forged = new net.minecraft.nbt.ListTag();
        forged.add(new ItemStack(Items.DIAMOND, 64).save(registries));
        data(root, 1).put("PaidMaterials", forged);
        var world = importFile(root, 3, 3, 0);
        try (var ignored = FactoryLimits.override(3, 2, 1)) {
            reject("limit"); // Two gauge blocks, three active slots.
        }
        assert world.materials.empty();
        var left = pos(BlockPos.ZERO);
        var right = pos(BlockPos.ZERO.east());
        var local = world.panelAt(right);
        assert world.getBlockState(BlockPos.ZERO.east(2)).is(Blocks.STONE);
        assert world.boards().stream().flatMap(board -> board.panels.values().stream()).allMatch(p -> frequency.equals(p.network));
        assert local.targeting.size() == 2 && local.targeting.contains(left) && world.panelAt(left).targetedBy.containsKey(right);
        assert local.targetedBy.get(left).amount == 2 && local.targetedBy.get(left).arrowBendMode == 3;
        assert local.recipeAddress.equals("装配") && local.recipeOutput == 4 && local.count == 17 && local.upTo;
        assert local.promiseClearingInterval == 10 && !local.redstonePowered && !local.waitingForNetwork;
        assert !local.satisfied && !local.promisedSatisfied && !local.isMissingAddress();
        assert FactorySnapshot.capture(world, false).gauges().stream().allMatch(p -> p.stock() == 0 && p.promised() == 0);
        assert local.activeCraftingArrangement.size() == 9 && local.activeCraftingArrangement.get(1).isEmpty();
        assert ItemStack.isSameItemSameComponents(local.activeCraftingArrangement.get(3), wood);
        assert ItemStack.isSameItemSameComponents(world.panelAt(left).getFilter(), wood);
        var book = new LayoutBook(host, frequency, () -> {});
        var row = new LayoutBook.Layout();
        row.setStackInSlot(0, paper);
        book.keep(row);
        var original = row.world();
        var chest = new net.neoforged.neoforge.items.ItemStackHandler(2);
        chest.setStackInSlot(0, new ItemStack(Items.COMPARATOR, 3));
        chest.setStackInSlot(1, new ItemStack(Items.STONE));
        assert world.materialChecklist().getRequiredAmount(Items.COMPARATOR) == 3;
        assert book.install(row, world, () -> List.of(chest)).isEmpty();
        assert chest.getStackInSlot(0).isEmpty() && chest.getStackInSlot(1).isEmpty();
        assert original.isClosed() && row.world() == world && !row.world().running();
        assert row.extractItem(0, 1, false) == paper && row.getStackInSlot(0).isEmpty();
        FactoryLogisticsCheck.checkImported(row.world(), right, wood);
        var bookData = new CompoundTag();
        book.write(bookData, registries);
        var reload = new LayoutBook(host, frequency, () -> {});
        reload.append(bookData, registries, false);
        assert reload.entries().getFirst().getStackInSlot(0).isEmpty();
        assert FactorySnapshot.capture(reload.world(0), false).gauges().stream()
                .anyMatch(p -> p.key().equals(right) && p.promised() == 4);
        var backpack = new net.neoforged.neoforge.items.ItemStackHandler(1);
        backpack.setStackInSlot(0, new ItemStack(Items.COMPARATOR, 63));
        var current = reload.entries().getFirst();
        var originalWorld = current.world();
        var remove = Blocks.AIR.defaultBlockState();
        assert reload.editBlock(current, right.pos(), remove, backpack, registries).equals("player_full");
        assert current.world() == originalWorld && originalWorld.panelAt(left).targetedBy.containsKey(right);
        assert backpack.getStackInSlot(0).getCount() == 63;
        backpack.setStackInSlot(0, new ItemStack(Items.COMPARATOR, 62));
        assert reload.editBlock(current, right.pos(), remove, backpack, registries).isEmpty();
        assert backpack.getStackInSlot(0).getCount() == 64 && originalWorld.isClosed();
        assert current.world().boardAt(right.pos()) == null && current.world().panelAt(left).targetedBy.isEmpty();
        assert current.world().materialChecklist().getRequiredAmount(Items.COMPARATOR) == 1;
        System.out.println("PASS: removing a wired two-slot board refunds both items or preserves the entire graph");
        reload.releaseWorlds();
        System.out.println("PASS: template -> shared book -> paper withdrawal -> order context -> persisted layout");
        var broken = root.copy();
        data(broken, 0).getCompound("top_left").remove("Targeting");
        NbtIo.writeCompressed(broken, file);
        reject("invalid");
        assert !world.isClosed() && local.targetedBy.get(left).amount == 2;
        book.releaseWorlds();
        var drawn = root.copy();
        var input = data(drawn, 1).getCompound("top_left").getList("TargetedBy", Tag.TAG_COMPOUND).getCompound(0);
        input.putString("deployer$id", "deployer:stock_connection");
        for (String bad : List.of("", "S?", "E".repeat(257))) {
            input.putString("deployer$path", bad);
            NbtIo.writeCompressed(drawn, file);
            reject("addon_extra");
        }
        input.putString("deployer$path", "EE");
        if (System.getProperty("draftDeployer") == null) {
            NbtIo.writeCompressed(drawn, file);
            reject("addon_extra");
        } else {
            var pathType = Class.forName("net.liukrast.deployer.lib.logistics.board.connection.ConnectionPath");
            var edgeType = com.simibubi.create.content.logistics.factoryBoard.FactoryPanelConnection.class;
            var matches = pathType.getMethod("matches", List.class, edgeType, BlockState.class, FactoryPanelPosition.class);
            var probe = new com.simibubi.create.content.logistics.factoryBoard.FactoryPanelConnection(left, 2);
            var path = List.of("NEES", "NWWS", "ENNW", "ESSW").stream().filter(candidate -> {
                try {
                    var decoded = (com.mojang.serialization.DataResult<?>) pathType.getMethod("decode", String.class).invoke(null, candidate);
                    return (boolean) matches.invoke(null, decoded.getOrThrow(), probe, gauge, right);
                } catch (ReflectiveOperationException error) { throw new AssertionError(error); }
            }).findFirst().orElseThrow();
            input.putString("deployer$path", path);
            input.putInt("arrow_bending", -1);
            var importedPath = importFile(drawn, 3, 3, 0);
            var restoredPath = new FactoryWorld(host, frequency, importedPath.save(registries), registries);
            importedPath.release();
            var link = restoredPath.panelAt(right).targetedBy.get(left);
            assert link.from.equals(left) && link.amount == 2;
            var tag = (CompoundTag) com.simibubi.create.content.logistics.factoryBoard.FactoryPanelConnection.CODEC
                    .encodeStart(net.minecraft.nbt.NbtOps.INSTANCE, link).getOrThrow();
            assert tag.getString("deployer$path").equals(path) && tag.getString("deployer$id").equals("deployer:stock_connection");
            assert (boolean) matches.invoke(null, edgeType.getMethod("deployer$getDrawnPath").invoke(link), link,
                    restoredPath.getBlockState(right.pos()), right);
            restoredPath.release();
            System.out.println("PASS: Deployer native path codec, coordinate translation, save/reload, malformed paths rejected");
        }
        var wide = root.copy();
        var cells = data(wide, 1).getCompound("top_left").getList("Craft", Tag.TAG_COMPOUND);
        var bottom = cells.remove(3);
        while (cells.size() < 24) cells.add(new CompoundTag());
        cells.add(bottom);
        var large = importFile(wide, 3, 3, 0);
        var again = new FactoryWorld(host, frequency, large.save(registries), registries);
        large.release();
        var grid = again.panelAt(right).activeCraftingArrangement;
        assert grid.size() == 25 && grid.get(3).isEmpty() && ItemStack.isSameItemSameComponents(grid.getLast(), wood);
        var view = FactorySnapshot.devices(again, false);
        FactoryFeatureCheck.roundTrip(registries, new FactorySnapshot.Update(1, 1, true, view));
        var icon = new GaugeControls(view).gauge(right);
        assert icon.pattern().size() == 25 && icon.displayCraft().getLast().is(wood.getItem());
        assert icon.displayCraft().getLast().getComponentsPatch().isEmpty();
        var draft = new NativeForm(icon);
        draft.bind(null, false);
        var entries = List.of(new NativeForm.Entry(left, 1, wood));
        assert draft.collect(PanelForm.Operation.SAVE, 1, icon.expiration(), false, null, entries, List.of()) == null;
        var changed = draft.collect(PanelForm.Operation.SAVE, 1, icon.expiration() == 8 ? 7 : 8, false, null, entries, List.of());
        assert changed.preserveCraft() && changed.inputs().getFirst().amount() == 2 && changed.output() == icon.output();
        var copy = again.copyForEdit(registries);
        var command = new GaugeAction(1, 1, 0, GaugeAction.Kind.CONFIGURE, right, right, 0, -1, "新地址", changed);
        assert GaugeEditor.apply(copy, command, ItemStack.EMPTY, registries).isEmpty();
        assert copy.panelAt(right).recipeAddress.equals("新地址") && ItemStack.matches(copy.panelAt(right).activeCraftingArrangement.getLast(), wood);
        var erase = new GaugeAction(1, 1, 0, GaugeAction.Kind.CLEAR_CRAFT, right, right, 0, -1, "");
        assert GaugeEditor.apply(copy, erase, ItemStack.EMPTY, registries).equals("gauge_craft");
        copy.release();
        FactoryLogisticsCheck.checkImported(again, right, wood);
        again.release();
        System.out.println("PASS: 5x5 blueprint -> reload -> Create order with exact cells and no client add-on");
        var rectangle = root.copy();
        var output = data(rectangle, 1).getCompound("top_left");
        var slots = output.getList("Craft", Tag.TAG_COMPOUND);
        var last = slots.remove(3);
        while (slots.size() < 14) slots.add(new CompoundTag());
        slots.add(last);
        NbtIo.writeCompressed(rectangle, file);
        reject("invalid"); // Never infer ambiguous dimensions from the cell count alone.
        for (int invalid : new int[]{0, 2, 4, 10, Integer.MAX_VALUE}) {
            output.putInt("extra_gauges$CraftWidth", invalid);
            NbtIo.writeCompressed(rectangle, file);
            reject("addon_extra");
        }
        output.putInt("extra_gauges$CraftWidth", 5);
        if (System.getProperty("draftExtra") == null) {
            NbtIo.writeCompressed(rectangle, file);
            reject("addon_extra");
        } else {
            var importedRect = importFile(rectangle, 3, 3, 0);
            var rect = new FactoryWorld(host, frequency, importedRect.save(registries), registries);
            importedRect.release();
            var product = rect.panelAt(right);
            assert ExtraGrid.matches(product, 5) && AddonPanels.canPublish(rect);
            assert product.activeCraftingArrangement.size() == 15 && ItemStack.matches(product.activeCraftingArrangement.getLast(), wood);
            var baseline = FactorySnapshot.devices(rect, false);
            FactoryFeatureCheck.roundTrip(registries, new FactorySnapshot.Update(1, 1, true, baseline));
            var display = new GaugeControls(baseline).gauge(right);
            assert display.extraWidth() == 5 && display.pattern().size() == 15;
            try (var mirror = new ClientFactoryLevel(new TestHost(true))) {
                mirror.update(baseline, registries);
                var rendered = (FactoryPanelBehaviour) mirror.behaviour(right);
                var detached = VirtualPanelScreen.display(rendered, display, "");
                assert ExtraGrid.matches(detached, 5) && ExtraGrid.matches(rendered, 3);
            }
            product.satisfied = !product.satisfied;
            var latest = FactorySnapshot.devices(rect, false);
            var patch = SnapshotDelta.between(baseline, latest);
            assert !patch.gauges().isEmpty() && patch.gauges().stream().allMatch(p -> p.extraWidth() == 0);
            assert latest.equals(SnapshotDelta.apply(baseline, patch));
            product.satisfied = !product.satisfied;
            var editCopy = rect.copyForEdit(registries);
            assert GaugeEditor.apply(editCopy, command, ItemStack.EMPTY, registries).isEmpty();
            assert ExtraGrid.matches(editCopy.panelAt(right), 5) && editCopy.panelAt(right).activeCraftingArrangement.size() == 15;
            var resetForm = new PanelForm(PanelForm.Operation.RESET, 1, -1, changed.inputs(), List.of(), false, false);
            var resetAction = new GaugeAction(1, 1, 0, GaugeAction.Kind.CONFIGURE, right, right, 0, -1, "", resetForm);
            assert GaugeEditor.apply(editCopy, resetAction, ItemStack.EMPTY, registries).isEmpty();
            assert ExtraGrid.matches(editCopy.panelAt(right), 3) && AddonPanels.width(editCopy.panelAt(right)) == 0;
            assert !editCopy.save(registries).toString().contains("extra_gauges$CraftWidth");
            editCopy.release();
            FactoryLogisticsCheck.checkImported(rect, right, wood);
            rect.release();
            System.out.println("PASS: Extra Gauges 5x3: native width, reload, preview, delta, detached form, reset, exact Create order");
        }
        data(broken, 0).putIntArray("ExportOrigin", new int[]{START.getX(), START.getY(), START.getZ()});
        var repaired = importFile(broken, 3, 3, 0);
        assert repaired.panelAt(left).targeting.contains(right) && repaired.panelAt(right).targetedBy.containsKey(left);
        repaired.release();
        data(broken, 1).getCompound("top_left").getList("TargetedBy", Tag.TAG_COMPOUND).getCompound(0)
                .getCompound("position").putIntArray("pos", new int[]{1, 2, 3});
        NbtIo.writeCompressed(broken, file);
        reject("invalid");
        var shortPattern = root.copy();
        data(shortPattern, 1).getCompound("top_left").getList("Craft", Tag.TAG_COMPOUND).remove(0);
        NbtIo.writeCompressed(shortPattern, file);
        reject("invalid");
        // Use a one-way edge so the source and target guards are tested independently.
        var single = new FactoryWorld(host, frequency);
        assert single.setBlock(a.pos(), gauge) && single.enablePanel(a);
        assert single.setBlock(b.pos(), gauge) && single.enablePanel(b);
        single.panelAt(b).addConnection(a);
        var oneWay = export(single, 2);
        single.release();
        importFile(oneWay, 2, 2, 0).release();
        for (int end : List.of(0, 1)) {
            var restocker = oneWay.copy();
            data(restocker, end).putBoolean("Restocker", true);
            NbtIo.writeCompressed(restocker, file);
            reject("invalid");
        }
        data(oneWay, 0).getCompound("top_left").remove("Targeting");
        data(oneWay, 1).getCompound("top_left").remove("TargetedBy");
        data(oneWay, 1).putBoolean("Restocker", true);
        var inactive = importFile(oneWay, 2, 2, 0);
        assert inactive.boardAt(right.pos()).restocker && !inactive.boardAt(left.pos()).restocker;
        inactive.release();
        var custom = root.copy();
        var lot = new CompoundTag();
        lot.putInt("lot", 42);
        var sample = wood.copy();
        sample.set(DataComponents.CUSTOM_DATA, net.minecraft.world.item.component.CustomData.of(lot));
        data(custom, 0).getCompound("top_left").put("Filter", sample.save(registries));
        var imported = importFile(custom, 3, 3, 0);
        assert ItemStack.matches(imported.panelAt(left).getFilter(), sample);
        imported.release();
        var richName = root.copy();
        data(richName, 0).getCompound("top_left").getCompound("Filter").getCompound("components")
                .putString("minecraft:custom_name", "{\"text\":\"injected\",\"hoverEvent\":{\"action\":\"show_item\"}}");
        NbtIo.writeCompressed(richName, file);
        reject("invalid");
        raw.getCompound("Filter").put("components", new CompoundTag());
        raw.getCompound("Filter").getCompound("components").put("minecraft:block_entity_data", new CompoundTag());
        NbtIo.writeCompressed(root, file);
        reject("invalid");
        System.out.println("PASS: native template, cycles, four-slot rebinding, Craft and names, transient data and incomplete graph rejection");
    }

    private void radio(BlockState gauge) throws Exception {
        var source = new FactoryWorld(host, UUID.randomUUID());
        assert source.setBlock(START, gauge) && source.enablePanel(pos(START));
        var channel = link.setValue(RedstoneLinkBlock.FACING, FactoryPanelBlock.connectedDirection(gauge));
        var here = source.panelAt(pos(START));
        for (int i = 1; i <= 2; i++) {
            assert source.setBlock(START.east(i), channel.setValue(RedstoneLinkBlock.RECEIVER, i == 1));
            here.addConnection(pos(START.east(i)));
            assert here.targetedByLinks.get(START.east(i)).amount == 1;
        }
        var root = export(source, 3);
        source.release();
        for (int i = 1; i <= 2; i++) {
            var linkData = data(root, i);
            assert linkData.getList("LinkedGauges", Tag.TAG_COMPOUND).size() == 1;
            // LinkBehaviour is deferred until the first native tick, which the test world never runs.
            linkData.putLong("LastKnownPosition", START.east(i).asLong());
            linkData.put("FrequencyFirst", new ItemStack(Items.GOLD_INGOT).save(registries));
            linkData.put("FrequencyLast", new ItemStack(Items.DIAMOND).save(registries));
        }
        var world = importFile(root, 3, 1, 2);
        try (var ignored = FactoryLimits.override(3, 1, 1)) {
            reject("limit"); // One channel, but two physical links.
        }
        var bill = world.materialChecklist();
        assert bill.getRequiredAmount(link.getBlock().asItem()) == 2;
        assert bill.getRequiredAmount(Items.COMPARATOR) == 1 && bill.required.size() == 2;
        assert bill.getRequiredAmount(Items.DIAMOND) == 0 && bill.getRequiredAmount(Items.GOLD_INGOT) == 0;
        System.out.println("PASS: two native radio blocks charged, frequency items excluded; schematic cannot mint receipts");
        var local = world.panelAt(pos(BlockPos.ZERO));
        assert local.targetedByLinks.size() == 2;
        assert local.targetedByLinks.get(BlockPos.ZERO.east()).from.pos().equals(BlockPos.ZERO.east());
        for (var edge : local.targetedByLinks.values())
            assert FactoryPanelBehaviour.linkAt(local.getWorld(), edge.from).getLinkedPanels().equals(List.of(pos(BlockPos.ZERO)));
        assert world.getBlockState(BlockPos.ZERO.east()).getValue(RedstoneLinkBlock.RECEIVER);
        assert !world.getBlockState(BlockPos.ZERO.east(2)).getValue(RedstoneLinkBlock.RECEIVER);
        var saved = world.save(registries);
        world.release();
        var defaults = root.copy();
        var wire = data(defaults, 0).getCompound("top_left").getList("TargetedByLinks", Tag.TAG_COMPOUND).getCompound(0);
        wire.putString("deployer$id", "deployer:redstone");
        if (System.getProperty("draftDeployer") != null) wire.putString("deployer$path", "EES");
        data(defaults, 1).remove("LinkedGauges");
        var indexed = importFile(defaults, 3, 1, 2);
        var peer = indexed.panelAt(pos(BlockPos.ZERO));
        if (System.getProperty("draftDeployer") != null) {
            var after = indexed.copyForEdit(registries);
            var wireless = after.panelAt(pos(BlockPos.ZERO)).targetedByLinks.values();
            assert wireless.stream().anyMatch(e -> ((CompoundTag) com.simibubi.create.content.logistics.factoryBoard.FactoryPanelConnection.CODEC
                    .encodeStart(net.minecraft.nbt.NbtOps.INSTANCE, e).getOrThrow()).getString("deployer$path").equals("EES"));
            after.release();
            System.out.println("PASS: Deployer redstone mode and path survive virtual edit copy");
        }
        assert FactoryPanelBehaviour.linkAt(peer.getWorld(), pos(BlockPos.ZERO.east())).getLinkedPanels()
                .equals(List.of(pos(BlockPos.ZERO)));
        indexed.release();
        wire.putString("deployer$id", "deployer:stock_connection");
        NbtIo.writeCompressed(defaults, file);
        reject("addon_extra");
        wire.putInt("deployer$id", 3);
        NbtIo.writeCompressed(defaults, file);
        reject("addon_extra");
        wire.remove("deployer$id");
        wire.put("deployer$path", new ListTag());
        NbtIo.writeCompressed(defaults, file);
        reject("addon_extra");
        for (String key : List.of("FrequencyFirst", "FrequencyLast")) {
            var carrier = root.copy();
            var frequencyItem = data(carrier, 1).getCompound(key);
            if (key.equals("FrequencyFirst")) frequencyItem.putString("id", "fluidlogistics:fluid_proxy/minecraft/water");
            else {
                var patch = new CompoundTag();
                patch.put("fluidlogistics:fluid_tank_content", new CompoundTag());
                frequencyItem.put("components", patch);
            }
            NbtIo.writeCompressed(carrier, file);
            reject("addon_fluid");
        }
        var disk = saved.copy();
        var diskWire = disk.getList("Blocks", Tag.TAG_COMPOUND).stream().map(value -> (CompoundTag) value)
                .filter(entry -> entry.contains("Board")).findFirst().orElseThrow().getCompound("Board")
                .getCompound("top_left").getList("TargetedByLinks", Tag.TAG_COMPOUND).getCompound(0);
        diskWire.putString("deployer$id", "deployer:redstone");
        var loaded = new FactoryWorld(host, frequency, disk, registries);
        assert loaded.panelAt(pos(BlockPos.ZERO)).targetedByLinks.size() == 2;
        loaded.release();
        diskWire.putString("deployer$id", "deployer:stock_connection");
        try {
            new FactoryWorld(host, frequency, disk, registries).release();
            throw new AssertionError("Wrong Deployer mode restored on a wireless edge");
        } catch (AddonPanels.Unsupported expected) { assert expected.getMessage().equals("addon_extra"); }
        var brokenMode = root.copy();
        for (Tag value : brokenMode.getList("palette", Tag.TAG_COMPOUND))
            ((CompoundTag) value).getCompound("Properties").remove("receiver");
        NbtIo.writeCompressed(brokenMode, file);
        reject("invalid");
        var corrupt = saved.copy();
        for (Tag value : corrupt.getList("Blocks", Tag.TAG_COMPOUND)) {
            var entry = (CompoundTag) value;
            if (entry.contains("Link")) entry.getCompound("State").getCompound("Properties").putBoolean("receiver", true);
        }
        try {
            new FactoryWorld(host, frequency, corrupt, registries);
            throw new AssertionError("Malformed receiver would restore as a transmitter");
        } catch (IllegalArgumentException rejected) { assert rejected.getMessage().contains("wireless mode"); }
        for (Tag value : saved.getList("Blocks", Tag.TAG_COMPOUND)) {
            var entry = (CompoundTag) value;
            if (!entry.contains("Link")) continue;
            var linkData = entry.getCompound("Link");
            assert ItemStack.parseOptional(registries, linkData.getCompound("FrequencyFirst")).is(Items.GOLD_INGOT);
            assert ItemStack.parseOptional(registries, linkData.getCompound("FrequencyLast")).is(Items.DIAMOND);
        }
        data(root, 1).remove("LastKnownPosition");
        data(root, 2).remove("LastKnownPosition");
        importFile(root, 3, 1, 2).release(); // infer solely from both LinkedGauges lists
        data(root, 1).putLong("LastKnownPosition", START.east(9).asLong());
        NbtIo.writeCompressed(root, file);
        reject("invalid");
        System.out.println("PASS: native LinkedGauges, both radio modes, absolute channel origins, invalid reverse link rejection");
    }

    private void limits() throws Exception {
        assert FactoryImporter.MAX_SIDE == 128 && FactoryImporter.MAX_VOLUME == 2_097_152;
        assert FactoryImporter.MAX_BLOCKS == FactoryImporter.MAX_VOLUME && FactoryImporter.MAX_PANELS == 4096
                && FactoryImporter.MAX_LINKS == 512;
        assert FactoryLimits.blocks() == 2_097_152 && FactoryLimits.panels() == 1024 && FactoryLimits.links() == 128;
        assert FactoryImporter.load(host, frequency, paper, "Other", registries, uploads).error().equals("owner");
        for (String fileName : List.of("../Owner_1/仪表 A.nbt", "..\\bad.nbt", "D:bad.nbt", "/bad.nbt", "a.txt")) {
            paper.set(AllDataComponents.SCHEMATIC_FILE, fileName);
            reject("invalid");
        }
        paper.set(AllDataComponents.SCHEMATIC_FILE, "no-such-file.nbt");
        reject("unavailable");
        paper.set(AllDataComponents.SCHEMATIC_FILE, NAME);
        CompoundTag root = new CompoundTag();
        var palette = new ListTag();
        palette.add(NbtUtils.writeBlockState(Blocks.STONE.defaultBlockState()));
        palette.add(NbtUtils.writeBlockState(Blocks.COMMAND_BLOCK.defaultBlockState()));
        root.put("palette", palette);
        var blocks = new ListTag();
        root.put("blocks", blocks);
        for (int i = 0; i < 2; i++) {
            var block = new CompoundTag();
            block.put("pos", vector(i, 0, 0));
            block.putInt("state", i);
            var data = new CompoundTag();
            data.putString("Command", "unused");
            block.put("nbt", data);
            blocks.add(block);
        }
        root.put("size", vector(2, 1, 1));
        var decor = importFile(root, 2, 0, 0);
        assert decor.getBlockState(BlockPos.ZERO.east()).is(Blocks.COMMAND_BLOCK);
        assert !decor.save(registries).toString().contains("unused");
        decor.release();
        try (var ignored = FactoryLimits.override(1, 1, 1)) {
            for (var skipped : List.of(Blocks.WATER, Blocks.LAVA, Blocks.NETHER_PORTAL, Blocks.END_PORTAL,
                    Blocks.POTTED_POPPY, Blocks.CANDLE_CAKE, BuiltInRegistries.BLOCK.get(
                            net.minecraft.resources.ResourceLocation.parse("test:invalid_material")))) {
                palette.set(1, NbtUtils.writeBlockState(skipped.defaultBlockState()));
                var mixed = importFile(root, 1, 0, 0);
                assert mixed.getBlockState(BlockPos.ZERO.east()).isAir();
                assert mixed.materialChecklist().getRequiredAmount(Items.STONE) == 1;
                var restored = new FactoryWorld(host, frequency, mixed.save(registries), registries);
                assert restored.positions().equals(java.util.Set.of(BlockPos.ZERO));
                restored.release();
                mixed.release();
                blocks.getCompound(0).putInt("state", 1);
                NbtIo.writeCompressed(root, file);
                reject("empty");
                blocks.getCompound(0).putInt("state", 0);
            }
        }
        palette.set(1, NbtUtils.writeBlockState(Blocks.FLOWER_POT.defaultBlockState()));
        var pot = importFile(root, 2, 0, 0);
        assert pot.getBlockState(BlockPos.ZERO.east()).is(Blocks.FLOWER_POT);
        assert pot.materialChecklist().getRequiredAmount(Items.FLOWER_POT) == 1;
        pot.release();
        var wet = Blocks.STONE_SLAB.defaultBlockState().setValue(
                net.minecraft.world.level.block.state.properties.BlockStateProperties.WATERLOGGED, true);
        palette.set(1, NbtUtils.writeBlockState(wet));
        var slab = importFile(root, 2, 0, 0);
        assert slab.getBlockState(BlockPos.ZERO.east()) == Blocks.STONE_SLAB.defaultBlockState();
        var dryReload = new FactoryWorld(host, frequency, slab.save(registries), registries);
        assert dryReload.getBlockState(BlockPos.ZERO.east()) == Blocks.STONE_SLAB.defaultBlockState();
        dryReload.release();
        assert slab.materialChecklist().getRequiredAmount(Items.STONE_SLAB) == 1;
        slab.release();
        palette.getCompound(1).putString("Name", "unknown:missing_block");
        NbtIo.writeCompressed(root, file);
        reject("invalid");
        palette.set(1, NbtUtils.writeBlockState(Blocks.AIR.defaultBlockState()));
        blocks.getCompound(0).putInt("state", 1);
        NbtIo.writeCompressed(root, file);
        reject("empty");
        blocks.getCompound(0).putInt("state", 0);
        blocks.getCompound(1).put("pos", vector(0, 0, 0));
        NbtIo.writeCompressed(root, file);
        reject("invalid");
        root.put("size", vector(128, 128, 128));
        blocks.getCompound(1).put("pos", vector(127, 127, 127));
        try (var ignored = FactoryLimits.override(1, 1, 1)) {
            var largePalette = palette.copy();
            while (largePalette.size() <= 8192) largePalette.add(palette.getCompound(0));
            root.put("palette", largePalette);
            blocks.getCompound(0).putInt("state", 8192);
            importFile(root, 1, 0, 0).release(); // Neither palette length nor air consumes the block quota.
            largePalette.set(1, NbtUtils.writeBlockState(Blocks.BARREL.defaultBlockState()));
            NbtIo.writeCompressed(root, file);
            reject("limit"); // A static container still takes one cell.
            root.put("palette", palette);
            blocks.getCompound(0).putInt("state", 0);
            blocks.getCompound(1).putInt("state", 0);
            NbtIo.writeCompressed(root, file);
            reject("limit");
        }
        importFile(root, 2, 0, 0).release();
        for (var bad : List.of(vector(129, 1, 1), vector(1, 129, 1), vector(1, 1, 129))) {
            root.put("size", bad);
            NbtIo.writeCompressed(root, file);
            reject("limit");
        }
        root.put("size", vector(128, 128, 127));
        NbtIo.writeCompressed(root, file);
        reject("invalid");
        root.put("size", vector(1, 1, 1));
        NbtIo.writeCompressed(root, file);
        reject("limit"); // Raw list cannot have more cells than the declared volume.
        root.put("size", vector(128, 128, 128));
        blocks.getCompound(1).putInt("state", palette.size());
        NbtIo.writeCompressed(root, file);
        reject("invalid");
        blocks.getCompound(1).putInt("state", 0);
        root.put("palettes", new ListTag());
        NbtIo.writeCompressed(root, file);
        reject("invalid");
        root.remove("palettes");
        NbtIo.writeCompressed(root, file);
        byte[] valid = Files.readAllBytes(file);
        Files.write(file, valid, StandardOpenOption.APPEND);
        reject("invalid"); // No concatenated members.
        Files.write(file, Arrays.copyOf(valid, valid.length + 1));
        reject("invalid");
        valid[valid.length - 8] ^= 1; // gzip CRC
        Files.write(file, valid);
        reject("invalid");
        CompoundTag nested = root;
        for (int i = 0; i < 64; i++) {
            var child = new CompoundTag();
            nested.put("ignored", child);
            nested = child;
        }
        NbtIo.writeCompressed(root, file);
        reject("limit");
        try (var out = Files.newByteChannel(file, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
            out.position(FactoryImporter.MAX_FILE_BYTES);
            out.write(ByteBuffer.wrap(new byte[]{0}));
        }
        reject("limit");
        for (String key : List.of("blocks", "palette")) {
            try (var out = structure()) {
                out.writeByte(Tag.TAG_LIST);
                out.writeUTF(key);
                out.writeByte(Tag.TAG_COMPOUND);
                out.writeInt((key.equals("blocks") ? FactoryImporter.MAX_VOLUME : SchematicReader.MAX_PALETTE) + 1);
            }
            reject("limit"); // Reject the length before allocating or reading even one element.
        }
        try (var out = structure()) {
            out.writeByte(Tag.TAG_BYTE_ARRAY);
            out.writeUTF("payload");
            out.writeInt(SchematicReader.MAX_METADATA_BYTES + 1);
        }
        reject("limit");
        Files.write(file, new byte[]{42});
        reject("invalid");
        System.out.println("PASS: owner and path isolation, passive block states without commands, duplicate positions and size limits");
    }

    private DataOutputStream structure() throws IOException {
        var out = new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(Files.newOutputStream(file))));
        out.writeByte(Tag.TAG_COMPOUND);
        out.writeUTF("");
        return out;
    }

    // Write the block list before both header fields without constructing a second in-memory NBT tree.
    private void writeCells(int count, int stones) throws IOException {
        try (var out = structure()) {
            out.writeByte(Tag.TAG_LIST);
            out.writeUTF("blocks");
            out.writeByte(Tag.TAG_COMPOUND);
            out.writeInt(count);
            for (int i = 0; i < count; i++) {
                out.writeByte(Tag.TAG_INT);
                out.writeUTF("state");
                out.writeInt(i < stones ? 0 : 1);
                out.writeByte(Tag.TAG_LIST);
                out.writeUTF("pos");
                out.writeByte(Tag.TAG_INT);
                out.writeInt(3);
                out.writeInt(i & 127);
                out.writeInt((i >>> 7) & 127);
                out.writeInt(i >>> 14);
                out.writeByte(Tag.TAG_END);
            }
            out.writeByte(Tag.TAG_LIST);
            out.writeUTF("palette");
            out.writeByte(Tag.TAG_COMPOUND);
            out.writeInt(stones == count ? 1 : 2);
            NbtUtils.writeBlockState(Blocks.STONE.defaultBlockState()).write(out);
            if (stones < count) NbtUtils.writeBlockState(Blocks.AIR.defaultBlockState()).write(out);
            out.writeByte(Tag.TAG_LIST);
            out.writeUTF("size");
            vector(128, 128, 128).write(out);
            out.writeByte(Tag.TAG_END);
        }
    }

    private void filteredBoundary() throws Exception {
        writeCells(16_384, 8193);
        try (var ignored = FactoryLimits.override(8192, 1, 1)) {
            reject("limit");
        }
        try (var ignored = FactoryLimits.override(8193, 1, 1)) {
            var result = load();
            assert result.world() != null && result.error().isEmpty() && result.blocks() == 8193 : result;
            assert result.world().getBlockState(new BlockPos(0, 64, 0)).is(Blocks.STONE);
            assert result.world().getBlockState(new BlockPos(1, 64, 0)).isAir();
            result.world().release();
            var root = SchematicReader.read(Files.readAllBytes(file));
            var queue = new FactoryWork();
            var cancelled = new FactoryWorld(host, frequency);
            var stop = new FactoryImporter(cancelled, registries);
            stop.begin(root);
            queue.submit(stop);
            queue.tick(false);
            assert !stop.done && !cancelled.published() && !cancelled.running();
            stop.close();
            queue.tick(true);
            assert cancelled.isClosed();
            var draft = new FactoryWorld(host, frequency);
            try (var print = new FactoryImporter(draft, registries)) {
                print.begin(root);
                queue.submit(print);
                int ticks = 0, progress = 0;
                while (!print.done && ticks++ < 800) {
                    queue.tick(true);
                    assert !draft.published() && !draft.running() && draft.gameTime() == 0 && draft.materials.empty();
                    assert print.percent() >= progress;
                    progress = print.percent();
                }
                assert ticks >= 7 && print.done && progress == 100 && print.error.isEmpty();
                assert print.take().world() == draft && draft.positionsView().size() == 8193;
                assert print.pricing().bill(draft).costs().matches(draft.price(null).costs());
                draft.release();
            }
            System.out.println("PASS: budgeted print cancel, unpublished until commit, monotone progress, identical filtered receipts");
        }
        System.out.println("PASS: 8193 retained stones plus 8191 filtered cells, configurable block boundary");
    }

    private void fullCube() throws IOException {
        writeCells(2_097_152, 2_097_152); // 72 MiB before gzip, one palette entry, no air.
        assert Files.size(file) > (2 << 20) && Files.size(file) <= FactoryImporter.MAX_FILE_BYTES;
        var result = load();
        assert result.world() != null && result.error().isEmpty() && result.blocks() == 2_097_152
                && result.panels() == 0 && result.links() == 0 : result;
        checkCube(result.world());
        var saved = result.world().save(registries);
        result.world().release();
        var reloaded = new FactoryWorld(host, frequency, saved, registries);
        checkCube(reloaded);
        reloaded.release();
        System.out.println("PASS: 128³ solid stone import and reload, 512 sections, 2097152 retained and priced");
    }

    private static void checkCube(FactoryWorld world) {
        assert world.terrain().size() == 512;
        assert world.getBlockState(BlockPos.ZERO).is(Blocks.STONE);
        assert world.getBlockState(new BlockPos(127, 127, 127)).is(Blocks.STONE);
        assert world.getBlockState(new BlockPos(128, 127, 127)).isAir();
        assert world.price(null).costs().totals().equals(Map.of(Items.STONE, 2_097_152L));
        assert world.materials.empty(); // Quotes and serialization must not mint receipts.
    }

    private static ListTag vector(int x, int y, int z) {
        var tag = new ListTag();
        for (int value : new int[]{x, y, z}) tag.add(IntTag.valueOf(value));
        return tag;
    }
}
