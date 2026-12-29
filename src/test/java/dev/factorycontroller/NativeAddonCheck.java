package dev.factorycontroller;

import java.util.List;
import java.util.UUID;

import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock.PanelSlot;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition;
import net.minecraft.world.item.ItemStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;

/** Optional real add-on classes, no client, no world files and no network. */
public final class NativeAddonCheck {
    public static Block templateBlock() { return BuiltInRegistries.BLOCK.get(Templates.ID); }
    public static boolean isGauge(BlockState state) {
        return state.getBlock() instanceof com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock;
    }
    public static Block gaugeBlock() { return BuiltInRegistries.BLOCK.get(net.minecraft.resources.ResourceLocation.parse("create:factory_gauge")); }
    private static BlockEntityType<BlockEntity> type;
    private static Block registerTemplate() throws Exception {
        var block = (Block) Class.forName(Templates.ROOT + "Block").getConstructor(BlockBehaviour.Properties.class).newInstance(Block.Properties.of());
        var constructor = Class.forName(Templates.ROOT + "BlockEntity").getConstructor(BlockEntityType.class, BlockPos.class, BlockState.class);
        type = BlockEntityType.Builder.<BlockEntity>of((pos, state) -> {
            try { return (BlockEntity) constructor.newInstance(type, pos, state); }
            catch (ReflectiveOperationException ex) { throw new AssertionError(ex); }
        }, block).build(null);
        Registry.register(BuiltInRegistries.BLOCK, Templates.ID, block);
        Registry.register(BuiltInRegistries.BLOCK_ENTITY_TYPE, Templates.ID, type);
        var item = (BlockItem) Class.forName(Templates.ROOT + "BlockItem").getConstructor(Block.class, Item.Properties.class).newInstance(block, new Item.Properties());
        Registry.register(BuiltInRegistries.ITEM, Templates.ID, item);
        item.registerBlocks(Item.BY_BLOCK, item);
        return block;
    }

    @SuppressWarnings("deprecation")
    static void run(RegistryAccess registries, BlockState gauge) {
        try {
            var loaded = net.neoforged.fml.ModList.class.getDeclaredMethod("setLoadedMods", List.class);
            loaded.setAccessible(true);
            loaded.invoke(net.neoforged.fml.ModList.get(), List.of());
            var registriesToFill = List.of(BuiltInRegistries.BLOCK, BuiltInRegistries.BLOCK_ENTITY_TYPE, BuiltInRegistries.ITEM);
            for (var registry : registriesToFill) ((MappedRegistry<?>) registry).unfreeze();
            var block = registerTemplate();
            var settings = Class.forName("com.molox.createimp.CreateImpConfig").getConstructor().newInstance();
            Class.forName("com.molox.createimp.CreateImp").getField("fixture").set(null, settings);
            boolean mixed = Boolean.getBoolean("checkFluidGauge");
            if (mixed) registerFluid();
            for (var registry : registriesToFill) registry.freeze();
            FactoryFeatureCheck.registerStates(gauge, block.defaultBlockState());
            var network = UUID.randomUUID();
            var a = create(block, network, registries);
            var b = create(block, network, registries);
            var item = BuiltInRegistries.ITEM.get(Templates.ID);
            var price = a.price(null);
            assert price.costs().totals().equals(java.util.Map.of(item, 1L));
            var tuned = new ItemStack(item);
            var tag = new CompoundTag();
            tag.putUUID("Freq", UUID.randomUUID());
            BlockItem.setBlockEntityData(tuned, type, tag);
            var bag = new net.neoforged.neoforge.items.ItemStackHandler(1);
            bag.setStackInSlot(0, tuned);
            assert MaterialExchange.settle(a.materials.difference(price, null), () -> List.of(bag)).isEmpty();
            assert bag.getStackInSlot(0).isEmpty();
            a.materials.record(price);
            assert MaterialExchange.settle(a.materials.difference(null, null), () -> List.of(bag)).isEmpty();
            assert ItemStack.matches(bag.getStackInSlot(0), new ItemStack(item));
            System.out.println("PASS: native template requirement, tuned debit and untuned refund");
            Object first = address(a), second = address(b);
            assert !first.equals(second) && lookup(network, first) == panel(a) && lookup(network, second) == panel(b);
            assert lookup(UUID.randomUUID(), first) == null;
            var level = (FactoryLevel) panel(a).getWorld();
            var alias = (BlockPos) first.getClass().getMethod("pos").invoke(first);
            assert level.getBlockEntity(alias) == panel(a).blockEntity && level.isLoaded(alias);
            assert panel(b).getWorld().getBlockEntity(alias) == null;
            assert VirtualSchematic.prepare(panel(a).blockEntity).contains("top_left");
            var saved = a.save(registries);
            var duplicate = new FactoryWorld(new TestHost(), network, saved, registries);
            duplicate.publish();
            try {
                tick(duplicate);
                throw new AssertionError("Duplicate template address took over an order");
            } catch (IllegalStateException expected) {
                assert expected.getMessage().equals("Duplicate template address");
            } finally { duplicate.release(); }
            assert lookup(network, first) == panel(a);
            a.pause();
            assert lookup(network, first) == null && lookup(network, second) == panel(b);
            assert !level.isLoaded(alias) && level.getBlockEntity(alias) == null;
            a.release();
            var restored = new FactoryWorld(new TestHost(), network, saved, registries);
            restored.publish();
            tick(restored);
            assert first.equals(address(restored)) && lookup(network, first) == panel(restored);
            restored.release();
            b.release();
            assert lookup(network, first) == null && lookup(network, second) == null;
            System.out.println("PASS: Improve native ticker and registry: same frequency/position, pause, reload, release");
            legacy(block, network, registries);
            editTemplate(block, network, registries, settings);
            order(block, gauge, network, registries);
            if (mixed) mixed(registries, network);
        } catch (Exception error) { throw new AssertionError(error); }
    }

    private static void legacy(Block block, UUID network, RegistryAccess registries) {
        for (boolean compact : List.of(false, true)) {
            var host = new TestHost();
            var old = new FactoryWorld(host, network);
            var state = net.minecraft.world.level.block.Blocks.STONE.defaultBlockState();
            assert old.setBlock(BlockPos.ZERO, state);
            if (compact) for (int i = 0; i < 256; i++)
                assert old.setBlock(new BlockPos(i % 16, 1, i / 16), net.minecraft.world.level.block.Blocks.DIRT.defaultBlockState());
            var saved = old.save(registries);
            old.release();
            var entries = saved.getList(compact ? "Sections" : "Blocks", net.minecraft.nbt.Tag.TAG_COMPOUND);
            var palette = compact ? entries.getCompound(0).getList("Palette", net.minecraft.nbt.Tag.TAG_COMPOUND) : entries;
            for (var raw : palette) {
                var row = (CompoundTag) raw;
                var encoded = compact ? row : row.getCompound("State");
                if (encoded.getString("Name").equals("minecraft:stone")) encoded.merge(net.minecraft.nbt.NbtUtils.writeBlockState(block.defaultBlockState()));
            }
            var copy = new FactoryWorld(host, network, saved, registries);
            assert copy.templateAt(BlockPos.ZERO).mask() == 0 && copy.materials.empty() && copy.positions().size() == (compact ? 257 : 1);
            copy.release();
        }
        System.out.println("PASS: legacy template shells stay inactive and unpaid in both terrain formats");
    }

    private static void editTemplate(Block block, UUID network, RegistryAccess registries, Object settings) throws Exception {
        var features = settings.getClass().getField("functionConfig").get(settings);
        var flags = features.getClass().getField("featureToggles").get(features);
        var enabled = flags.getClass().getField("templateDemandModeEnabled");
        var world = new FactoryWorld(new TestHost(), network);
        assert world.setBlock(BlockPos.ZERO, block.defaultBlockState());
        var output = new FactoryPanelPosition(BlockPos.ZERO, PanelSlot.TOP_LEFT);
        var input = new FactoryPanelPosition(BlockPos.ZERO, PanelSlot.BOTTOM_RIGHT);
        var data = new CompoundTag();
        for (var key : List.of(output, input)) {
            var slot = new CompoundTag();
            slot.put("Filter", new CompoundTag());
            slot.putInt("RecipeOutput", 1);
            data.put(key.slot().getSerializedName(), slot);
        }
        world.templateAt(BlockPos.ZERO).read(data, network, registries);
        for (var key : List.of(output, input)) {
            var pick = new GaugeAction(1, 1, 0, GaugeAction.Kind.PICK_FILTER, key, key, 0, -1, "");
            assert GaugeEditor.apply(world, pick, new ItemStack(key == output ? net.minecraft.world.item.Items.IRON_BLOCK
                    : net.minecraft.world.item.Items.IRON_INGOT), registries).isEmpty();
        }
        var link = new GaugeAction(1, 1, 0, GaugeAction.Kind.CONNECT, output, input, 9, -1, "");
        assert GaugeEditor.apply(world, link, ItemStack.EMPTY, registries).isEmpty();
        var form = new PanelForm(PanelForm.Operation.SAVE, 1, -1, List.of(new PanelForm.Input(input, 9)), List.of(), true, false);
        var save = new GaugeAction(1, 1, 0, GaugeAction.Kind.CONFIGURE, output, output, 0, -1, "", form);
        enabled.setBoolean(flags, false);
        assert "addon_improve".equals(GaugeEditor.apply(world, save, ItemStack.EMPTY, registries));
        enabled.setBoolean(flags, true);
        assert GaugeEditor.apply(world, save, ItemStack.EMPTY, registries).isEmpty();
        var reopened = new FactoryWorld(new TestHost(), network, world.save(registries), registries);
        var board = reopened.templateAt(BlockPos.ZERO);
        var state = board.preview(output.slot());
        assert state.demand() && state.inputs().equals(List.of(input)) && state.inputAmounts().equals(List.of(9));
        TemplateEdit.verify();
        var dest = new FactoryPanelPosition(BlockPos.ZERO, PanelSlot.TOP_RIGHT);
        assert PanelMove.apply(reopened, input, dest).isEmpty();
        assert board.preview(output.slot()).inputs().equals(List.of(dest)) && board.preview(output.slot()).demand();
        var moved = new FactoryWorld(new TestHost(), network, reopened.save(registries), registries);
        assert moved.templateAt(BlockPos.ZERO).preview(output.slot()).inputs().equals(List.of(dest));
        moved.release();
        assert PanelMove.apply(reopened, dest, input).isEmpty();
        System.out.println("PASS: native template moveTo preserves wiring, amounts and demand on reload");
        var cycle = new GaugeAction(1, 1, 0, GaugeAction.Kind.CONNECT, input, output, 1, -1, "");
        assert "gauge_wire".equals(GaugeEditor.apply(world, cycle, ItemStack.EMPTY, registries));
        world.release();
        var drop = new PanelForm(PanelForm.Operation.DROP, 1, -1, form.inputs(), List.of(), true, false);
        assert GaugeEditor.apply(reopened, new GaugeAction(1, 1, 0, GaugeAction.Kind.CONFIGURE, output, input, 0, -1, "", drop),
                ItemStack.EMPTY, registries).isEmpty();
        assert board.preview(output.slot()).inputs().isEmpty() && !board.preview(output.slot()).demand();
        assert ((java.util.Set<?>) TemplateEdit.Fields.TARGETS.get(board.slots.get(input.slot()))).isEmpty();
        reopened.release();
        System.out.println("PASS: template picker, native wiring, demand gate, reload, cycle rejection and disconnect");
    }

    private static void order(Block block, BlockState gauge, UUID network, RegistryAccess registries) throws Exception {
        var world = new FactoryWorld(new TestHost(), network);
        var source = new com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition(BlockPos.ZERO.east(), PanelSlot.TOP_LEFT);
        assert world.setBlock(source.pos(), gauge) && world.enablePanel(source);
        assert world.panelAt(source).setFilter(new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.IRON_INGOT));
        assert world.setBlock(BlockPos.ZERO, block.defaultBlockState());
        var data = new CompoundTag();
        var slot = new CompoundTag();
        slot.put("Filter", new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.IRON_BLOCK).save(registries));
        slot.putInt("RecipeOutput", 1);
        slot.putString("RecipeAddress", "test");
        var edge = new com.simibubi.create.content.logistics.factoryBoard.FactoryPanelConnection(source, 9);
        slot.put("TargetedBy", com.simibubi.create.content.logistics.factoryBoard.FactoryPanelConnection.CODEC.listOf()
                .encodeStart(net.minecraft.nbt.NbtOps.INSTANCE, List.of(edge)).getOrThrow());
        data.put("top_left", slot);
        world.templateAt(BlockPos.ZERO).read(data, network, registries);
        var key = new FactoryPanelPosition(BlockPos.ZERO, PanelSlot.TOP_LEFT);
        var otherSlot = new FactoryPanelPosition(source.pos(), PanelSlot.BOTTOM_LEFT);
        assert PanelMove.apply(world, source, otherSlot).isEmpty();
        assert world.templateAt(key.pos()).preview(key.slot()).inputs().equals(List.of(otherSlot));
        var relocated = world.copyForEdit(registries);
        var dest = new FactoryPanelPosition(BlockPos.ZERO.west(), key.slot());
        var facing = com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock.connectedDirection(block.defaultBlockState());
        if (facing.getAxis() == net.minecraft.core.Direction.Axis.X) dest = new FactoryPanelPosition(BlockPos.ZERO.north(), key.slot());
        var backing = dest.pos().relative(facing.getOpposite());
        assert relocated.setBlock(backing, net.minecraft.world.level.block.Blocks.STONE.defaultBlockState());
        var level = (FactoryLevel) relocated.templateAt(key.pos()).entity.getLevel();
        var orderAddress = level.orders.address(key.pos());
        assert PanelMove.apply(relocated, key, dest).isEmpty();
        assert relocated.templateAt(key.pos()) == null && orderAddress.equals(level.orders.address(dest.pos()));
        var restored = new FactoryWorld(new TestHost(), network, relocated.save(registries), registries);
        var moved = restored.templateAt(dest.pos()).preview(dest.slot());
        assert moved.inputs().equals(List.of(otherSlot)) && moved.inputAmounts().equals(List.of(9));
        restored.release();
        relocated.release();
        assert PanelMove.apply(world, otherSlot, source).isEmpty();
        System.out.println("PASS: Create producer to Improve consumer, cross-board relocation and persistent order address");
        var form = new PanelForm(PanelForm.Operation.SAVE, 2, -1, List.of(new PanelForm.Input(source, 18)), List.of(), false, false);
        assert GaugeEditor.apply(world, new GaugeAction(1, 1, 0, GaugeAction.Kind.CONFIGURE, key, key, 0, -1, "local", form),
                ItemStack.EMPTY, registries).isEmpty();
        TemplateEdit.Fields.STOCK.setInt(panel(world), 37);
        var view = FactorySnapshot.devices(world, false);
        var display = view.gauges().stream().filter(g -> g.key().equals(key)).findFirst().orElseThrow();
        assert display.output() == 2 && display.inputAmounts().equals(List.of(18)) && display.stock() == 37;
        try (var mirror = new ClientFactoryLevel(new TestHost(true))) {
            mirror.update(view, registries);
            var local = mirror.behaviour(key);
            assert local != null && local != panel(world) && local.getFilter().is(net.minecraft.world.item.Items.IRON_BLOCK);
            assert PreviewMesh.countLabel(local).getString().contains("37") : local.getCountLabelForValueBox();
            assert ((java.util.Map<?, ?>) TemplateEdit.Fields.INPUTS.get(local)).size() == 1;
            var detached = AddonPage.display(mirror, display, "local");
            assert detached != local && TemplateEdit.Fields.OUTPUT.getInt(detached) == 2;
            assert TemplateEdit.Fields.ADDRESS.get(detached).equals("local") && TemplateEdit.Fields.ADDRESS.get(local).equals("");
            TemplateEdit.Fields.DEMAND.setBoolean(detached, true);
            assert !TemplateEdit.Fields.DEMAND.getBoolean(local);
        }
        var original = new PanelForm(PanelForm.Operation.SAVE, 1, -1, List.of(new PanelForm.Input(source, 9)), List.of(), false, false);
        assert GaugeEditor.apply(world, new GaugeAction(1, 1, 0, GaugeAction.Kind.CONFIGURE, key, key, 0, -1, "", original),
                ItemStack.EMPTY, registries).isEmpty();
        assert TemplateEdit.Fields.ADDRESS.get(panel(world)).equals("local");
        var addressOnly = new GaugeAction(1, 1, 0, GaugeAction.Kind.ADDRESS, key, key, 0, -1, "模板装配站");
        assert GaugeEditor.apply(world, addressOnly, ItemStack.EMPTY, registries).isEmpty();
        var reopened = new FactoryWorld(new TestHost(), network, world.save(registries), registries);
        assert TemplateEdit.Fields.ADDRESS.get(panel(reopened)).equals("模板装配站");
        assert reopened.templateAt(key.pos()).preview(key.slot()).inputAmounts().equals(List.of(9));
        var erase = new GaugeAction(1, 1, 0, GaugeAction.Kind.ADDRESS, key, key, 0, -1, "");
        assert GaugeEditor.apply(reopened, erase, ItemStack.EMPTY, registries).isEmpty() : "template refused explicit clear";
        assert TemplateEdit.Fields.ADDRESS.get(panel(reopened)).equals("");
        assert reopened.templateAt(key.pos()).preview(key.slot()).inputAmounts().equals(List.of(9));
        reopened.release();
        System.out.println("PASS: template form, protected address, client input mirror and native stock label");
        world.publish();
        world.start(Level.OVERWORLD, BlockPos.ZERO);
        tick(world);
        assert TemplateEdit.Fields.ADDRESS.get(panel(world)).equals("模板装配站");
        var other = new FactoryWorld(new TestHost(), network);
        assert other.setBlock(BlockPos.ZERO, gauge);
        try {
            var targets = (List<?>) panel(world).getClass().getMethod("collectOrderableTemplates", UUID.class).invoke(null, network);
            assert targets.size() == 1;
            var target = targets.getFirst();
            assert target.getClass().getMethod("position").invoke(target).equals(address(world));
            String name = "com.molox.createimp.block.template_panel.TemplateMaterialCalculator";
            var ordered = Class.forName(name + "$OrderedTemplate").getConstructors()[0].newInstance(target, 2);
            var request = Class.forName(name + "$RequestEntry").getMethod("ofTemplate", ordered.getClass()).invoke(null, ordered);
            var result = Class.forName(name).getMethod("calculate", Level.class, UUID.class, List.class, boolean.class)
                    .invoke(null, other.boardAt(BlockPos.ZERO).getLevel(), network, List.of(request), false);
            assert !(boolean) result.getClass().getMethod("anyChainBroken").invoke(result);
            var missing = (List<?>) result.getClass().getMethod("missing").invoke(result);
            assert missing.size() == 1 && missing.getFirst() instanceof com.simibubi.create.content.logistics.BigItemStack needed
                    && needed.stack.is(net.minecraft.world.item.Items.IRON_INGOT) && needed.count == 18 : missing;
            System.out.println("PASS: Improve collected and resolved a virtual order; native calculator requested 18 ingots for 2 blocks");
        } finally { world.release(); other.release(); }
    }

    private static Class<?> fluid(String name) throws Exception { return Class.forName("com.yision.fluidlogistics." + name); }

    @SuppressWarnings("unchecked")
    private static void registerFluid() throws Exception {
        var registered = (Item) fluid("content.logistics.factoryGauge.RegisteredFactoryGaugeItem")
                .getConstructor(net.minecraft.resources.ResourceLocation.class, Item.Properties.class).newInstance(FluidGauges.TYPE, new Item.Properties());
        Registry.register(BuiltInRegistries.ITEM, "fluidlogistics:fluid_factory_gauge", registered);
        Registry.register(BuiltInRegistries.ITEM, "fluidlogistics:compressed_storage_tank", new Item(new Item.Properties().stacksTo(1)));
        var proxy = fluid("content.logistics.fluidPackage.FluidProxyItem").getDeclaredConstructors()[0];
        proxy.setAccessible(true);
        var registry = fluid("content.logistics.fluidPackage.FluidProxyRegistry");
        var field = registry.getDeclaredField("PROXIES");
        field.setAccessible(true);
        var map = (java.util.Map<Object, Item>) field.get(null);
        // The third proxy tests identity, not Aeronautics chemistry. No Aeronautics code is loaded.
        var fluids = net.minecraft.world.level.material.Fluids.class;
        for (var key : List.of("minecraft/water", "minecraft/lava", "aeronautics/levitite_blend")) {
            var f = fluids.getField(key.endsWith("water") ? "WATER" : key.endsWith("lava") ? "LAVA" : "FLOWING_WATER").get(null);
            var item = (Item) proxy.newInstance(f);
            Registry.register(BuiltInRegistries.ITEM, "fluidlogistics:fluid_proxy/" + key, item);
            map.put(f, item);
        }
        var items = registry.getDeclaredField("items");
        items.setAccessible(true);
        items.set(null, List.copyOf(map.values()));
        var types = fluid("api.packager.PackageResourceTypes");
        types.getMethod("registerBuiltIns").invoke(null);
        var gaugeType = fluid("api.factorygauge.FactoryGaugeType");
        var probe = fluid("content.logistics.factoryGauge.builtin.FluidContainerProbe").getField("INSTANCE").get(null);
        var gauge = gaugeType.getConstructors()[0].newInstance(FluidGauges.TYPE, types.getField("FLUID").get(null),
                (java.util.function.Supplier<Item>) () -> registered, probe);
        fluid("api.factorygauge.FactoryGauges").getMethod("register", gaugeType).invoke(null, gauge);
    }

    private static void fluidRuntime(UUID network, RegistryAccess registries) {
        var w = new FactoryWorld(new TestHost(), network);
        try {
            var in = new FactoryPanelPosition(BlockPos.ZERO, PanelSlot.TOP_LEFT);
            var out = new FactoryPanelPosition(BlockPos.ZERO, PanelSlot.TOP_RIGHT);
            assert w.setBlock(BlockPos.ZERO, gaugeBlock().defaultBlockState());
            var board = w.boardAt(BlockPos.ZERO);
            var water = BuiltInRegistries.ITEM.get(net.minecraft.resources.ResourceLocation.parse("fluidlogistics:fluid_proxy/minecraft/water"));
            for (var key : List.of(in, out)) {
                assert PanelDevices.add(w, board, key.slot(), new ItemStack(FluidGauges.item()));
                assert w.panelAt(key).setFilter(new ItemStack(water));
            }
            var p = w.panelAt(out);
            var spec = PanelGesture.board(p);
            assert spec != null && spec.nativeBoard().rows().size() == 2 && spec.initial().equals(p.getValueSettings());
            for (int row : new int[]{1, 0, 1}) {
                var selected = new com.simibubi.create.foundation.blockEntity.behaviour.ValueSettingsBehaviour.ValueSettings(row, 7);
                var edit = new GaugeAction(1, 1, 1, GaugeAction.Kind.SETTINGS, out, out, GaugeAction.pack(selected), -1, "");
                assert GaugeEditor.apply(w, edit, ItemStack.EMPTY, registries).isEmpty();
                assert PanelGesture.board(p).initial().equals(selected) : p.getValueSettings();
                assert FactoryLogistics.target(p) == (row == 0 ? 70 : 70000) : p.getAmount();
                assert w.panelAt(in).getAmount() == 0;
                var copy = new FactoryWorld(new TestHost(), network, w.save(registries), registries);
                try {
                    assert PanelGesture.board(copy.panelAt(out)).initial().equals(selected);
                    assert FluidSettings.capture(copy.panelAt(out)).equals(FluidSettings.capture(p));
                } finally { copy.release(); }
            }
            for (var kind : List.of(GaugeAction.Kind.UNIT, GaugeAction.Kind.TARGET)) {
                var forged = new GaugeAction(1, 1, 1, kind, out, out, 1, -1, "");
                assert "addon_fluid".equals(GaugeEditor.apply(w, forged, ItemStack.EMPTY, registries));
            }
            var view = FactorySnapshot.devices(w, true);
            var gauge = new GaugeControls(view).gauge(out);
            assert PanelGesture.tap(gauge) == PanelGesture.Tap.REQUEST_FORM;
            assert new GaugeControls.Press(0, 0, 1, out, 1).opensSlider(5, out, gauge);
            try (var mirror = new ClientFactoryLevel(new TestHost(true))) {
                mirror.update(view, registries);
                var local = (com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBehaviour) mirror.behaviour(out);
                assert PanelGesture.board(local).initial().equals(p.getValueSettings());
            }
            System.out.println("PASS: resource hold, native 70/70000 mB units, mirror, reload and legacy unit veto");
            assert !FluidGauges.pausedOutput(w, item -> true) : "monitor without recipe";
            var edge = new com.simibubi.create.content.logistics.factoryBoard.FactoryPanelConnection(in, 1000);
            p.targetedBy.put(in, edge);
            p.recipeOutput = 1000;
            assert FluidGauges.pausedOutput(w, item -> item == water);
            assert !FluidGauges.pausedOutput(w, item -> item == net.minecraft.world.item.Items.STONE);
            board.restocker = true;
            assert !FluidGauges.pausedOutput(w, item -> true);
            board.restocker = false;
            int max = FluidGauges.batchLimit(p);
            assert max >= 1000;
            var level = (FactoryLevel) board.getLevel();
            w.start(Level.OVERWORLD, BlockPos.ZERO);
            assert !FluidGauges.pausedOutput(w, item -> true);
            System.out.println("PASS: reload baseline only for paused matching fluid recipes, not monitors, restockers or running boards");
            level.tickGauges(false); // Run full preflight, without an actual stock network.
            p.recipeOutput = edge.amount = max;
            level.tickGauges(false);
            edge.amount++;
            try { level.tickGauges(false); throw new AssertionError("oversized fluid input"); }
            catch (IllegalStateException expected) { assert expected.getMessage().contains("input"); }
            edge.amount = 1; p.recipeOutput++;
            try { level.tickGauges(false); throw new AssertionError("oversized fluid output"); }
            catch (IllegalStateException expected) { assert expected.getMessage().contains("recipe"); }
            System.out.println("PASS: fluid runtime accepts 1000 mB and policy limit; rejects excessive input/output");
        } finally { w.release(); }
    }

    private static void mixed(RegistryAccess registries, UUID network) throws Exception {
        fluid("api.packager.PackageResources").getMethod("bootstrap").invoke(null);
        fluid("api.factorygauge.FactoryGauges").getMethod("bootstrap").invoke(null);
        var bind = Class.forName("dev.factorycontroller.FluidGauges$Api").getDeclaredMethod("bind");
        bind.setAccessible(true);
        var api = FluidGauges.class.getDeclaredField("API");
        api.setAccessible(true);
        api.set(null, java.util.Objects.requireNonNull(bind.invoke(null)));
        FluidGauges.verify();
        var catalog = new PanelCatalog.Builder();
        FluidGauges.register(catalog);
        PanelDevices.install(catalog, null);
        FluidSettings.verify();
        PickerSession.verify();
        var item = FluidGauges.item();
        var tuned = new ItemStack(item);
        var tag = new CompoundTag();
        tag.putUUID("Freq", UUID.randomUUID());
        BlockItem.setBlockEntityData(tuned, ((com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock) gaugeBlock()).getBlockEntityType(), tag);
        var bag = new net.neoforged.neoforge.items.ItemStackHandler(1);
        bag.setStackInSlot(0, tuned);
        var key = FactoryMaterials.Key.receipt(tuned);
        assert ItemStack.matches(key.stack(), new ItemStack(item));
        assert MaterialExchange.settle(java.util.Map.of(key, 1L), () -> List.of(bag)).isEmpty() && bag.getStackInSlot(0).isEmpty();
        assert MaterialExchange.settle(java.util.Map.of(key, -1L), () -> List.of(bag)).isEmpty();
        assert ItemStack.matches(bag.getStackInSlot(0), new ItemStack(item));
        System.out.println("PASS: registered FluidLogistics gauge, tuned debit and untuned refund");
        fluidRuntime(network, registries);
        if (System.getProperty("checkSchematic") == null) return;
        var host = new TestHost();
        var reader = SchematicReader.read(java.nio.file.Files.readAllBytes(java.nio.file.Path.of(System.getProperty("checkSchematic"))));
        var world = new FactoryWorld(host, network);
        var ctor = FactoryImporter.class.getDeclaredConstructors()[0];
        ctor.setAccessible(true);
        var build = FactoryImporter.class.getDeclaredMethod("build", SchematicReader.class);
        build.setAccessible(true);
        var result = (FactoryImporter.Result) build.invoke(ctor.newInstance(world, registries), reader);
        assert result.panels() == 24 && world.templates().size() == 2 && result.blocks() == 6;
        var bill = world.price(null);
        assert bill.costs().totals().get(BuiltInRegistries.ITEM.get(Templates.ID)) == 8L;
        world.materials.record(bill);
        var saved = world.save(registries);
        world.release();
        var copy = new FactoryWorld(host, network, saved, registries);
        assert copy.templates().stream().mapToInt(t -> Integer.bitCount(t.mask())).sum() == 8;
        int fluids = 0, filtered = 0;
        for (var board : copy.boards()) for (var panel : board.panels.values()) if (FluidGauges.fluid(panel)) {
            fluids++;
            if (!panel.getFilter().isEmpty()) filtered++;
        }
        assert fluids == 9 && filtered == 3;
        var view = FactorySnapshot.devices(copy, true);
        assert view.gauges().size() == 24 && view.cells().size() == 6;
        FactoryFeatureCheck.roundTrip(registries, new FactorySnapshot.Update(1, 1, true, view));
        assert view.gauges().stream().filter(g -> g.fluid() != null).count() == 9;
        try (var mirror = new ClientFactoryLevel(new TestHost(true))) {
            mirror.update(view, registries);
            for (var g : view.gauges()) {
                var panel = mirror.behaviour(g.key());
                assert panel != null && panel.isActive() : g;
                if (g.fluid() != null) assert FluidGauges.fluid((com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBehaviour) panel);
            }
        }
        var active = view.gauges().stream().filter(g -> g.fluid() != null && g.item() != net.minecraft.world.item.Items.AIR).findFirst().orElseThrow();
        var target = active.key();
        var settings = new FluidSettings(16000, 500, 4000, 1000, true);
        var form = new PanelForm(PanelForm.Operation.SAVE, 1000, 5, List.of(), List.of(), false, false, settings);
        var command = new GaugeAction(1, 1, 0, GaugeAction.Kind.CONFIGURE, target, target, 0, -1, "tank", form);
        var staged = copy.copyForEdit(registries);
        String error = GaugeEditor.apply(staged, command, ItemStack.EMPTY, registries);
        assert error.isEmpty() : error;
        var after = new FactoryWorld(new TestHost(), network, staged.save(registries), registries);
        staged.release();
        var savedView = FactorySnapshot.devices(after, false);
        FactoryFeatureCheck.roundTrip(registries, new FactorySnapshot.Update(1, 2, true, savedView));
        var savedGauge = savedView.gauges().stream().filter(g -> g.key().equals(target)).findFirst().orElseThrow();
        assert savedGauge.target() == 16000 && savedGauge.output() == 1000 && savedGauge.fluid().equals(settings) : savedGauge;
        var transfer = after.copyForEdit(registries);
        // The standalone Create board prices every imported slot as a comparator. Simulate
        // buying this particular slot with the actual resource item, leaving its siblings alone.
        var vacant = after.copyForEdit(registries);
        var clearSlot = new GaugeAction(1, 1, 0, GaugeAction.Kind.REMOVE_SLOT, target, target, 0, -1, "");
        assert GaugeEditor.apply(vacant, clearSlot, ItemStack.EMPTY, registries).isEmpty();
        var originalReceipt = FactoryMaterials.changeSlot(after, vacant, target, ItemStack.EMPTY);
        assert originalReceipt.keySet().iterator().next().stack().is(net.minecraft.world.item.Items.COMPARATOR);
        FactoryMaterials.changeSlot(vacant, transfer, target, new ItemStack(FluidGauges.item()));
        vacant.release();
        var state = transfer.getBlockState(target.pos());
        var face = com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock.connectedDirection(state);
        var delta = face.getAxis() == net.minecraft.core.Direction.Axis.X ? net.minecraft.core.Direction.SOUTH : net.minecraft.core.Direction.EAST;
        var remote = new FactoryPanelPosition(target.pos().relative(delta, 6), PanelSlot.BOTTOM_RIGHT);
        assert transfer.setBlock(remote.pos().relative(face.getOpposite()), net.minecraft.world.level.block.Blocks.STONE.defaultBlockState());
        var movedFluid = PanelMove.apply(transfer, target, remote);
        assert movedFluid.isEmpty() : movedFluid;
        var checked = new FactoryWorld(new TestHost(), network, transfer.save(registries), registries);
        assert checked.panelAt(target) == null && settings.equals(FluidSettings.capture(checked.panelAt(remote)));
        assert checked.panelAt(remote).getFilter().is(active.item()) && checked.panelAt(remote).recipeAddress.equals("tank");
        var removed = checked.copyForEdit(registries);
        var drop = new GaugeAction(1, 1, 0, GaugeAction.Kind.REMOVE_SLOT, remote, remote, 0, -1, "");
        assert GaugeEditor.apply(removed, drop, ItemStack.EMPTY, registries).isEmpty();
        var refund = FactoryMaterials.changeSlot(checked, removed, remote, ItemStack.EMPTY);
        assert refund.size() == 1 && refund.get(new FactoryMaterials.Key(new ItemStack(FluidGauges.item()))) == -1L;
        removed.release();
        checked.release();
        transfer.release();
        System.out.println("PASS: typed fluid move keeps proxy, settings, address and fluid receipt after reload");
        try (var mirror = new ClientFactoryLevel(new TestHost(true))) {
            mirror.update(savedView, registries);
            var local = mirror.behaviour(target);
            var detached = (com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBehaviour) AddonPage.display(mirror, savedGauge,"tank");
            assert detached != local && detached.recipeAddress.equals("tank") && detached.promiseClearingInterval == 5;
            assert ((com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBehaviour)local).recipeAddress.isEmpty();
            assert settings.equals(FluidSettings.capture(detached));
            var label = PreviewMesh.countLabel(local);
            var amount = FluidDisplay.format(local.getFilter(), 16000);
            assert label != null && label.getString().contains(amount) : label + " / " + amount;
            System.out.println("PASS: detached fluid controls, native units and surface label: " + label.getString());
        }
        var reset = new PanelForm(PanelForm.Operation.RESET, 1, -1, List.of(), List.of(), false, false, settings);
        assert GaugeEditor.apply(after, new GaugeAction(1, 1, 0, GaugeAction.Kind.CONFIGURE, target, target, 0, -1, "", reset),
                ItemStack.EMPTY, registries).isEmpty();
        assert after.panelAt(target).getFilter().isEmpty() && !after.panelAt(target).forceClearPromises;
        var inventory = new net.minecraft.world.entity.player.Inventory(null);
        var action = new GaugeAction(1, 1, 0, GaugeAction.Kind.PICK_FILTER, target, target, 0, -1, "");
        var page = new VirtualPanelPicker.Page(null, action, after, after.geometryVersion(), net.minecraft.network.chat.Component.empty());
        var server = page.createMenu(17, inventory, null);
        assert PickerSession.of(server).level() == after.panelAt(target).getWorld();
        inventory.setItem(9, new ItemStack(active.item()));
        server.quickMoveStack(null, 0);
        assert server.ghostInventory.getStackInSlot(0).is(active.item()) && inventory.getItem(9).is(active.item());
        assert PickerSession.of(server).selection(VirtualPanelPicker.CANCEL).isEmpty() && after.panelAt(target).getFilter().isEmpty();
        var buf = new net.minecraft.network.RegistryFriendlyByteBuf(io.netty.buffer.Unpooled.buffer(), registries);
        try (var mirror = new ClientFactoryLevel(new TestHost(true))) {
            page.writeClientSideData(server, buf);
            var client = PickerSession.client(17, inventory, buf);
            assert buf.readableBytes() == 0 && client.contentHolder == null && PickerSession.of(client).fluid.equals(target);
            mirror.update(FactorySnapshot.devices(after, false), registries);
            client.contentHolder = (com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBehaviour) mirror.behaviour(target);
            assert PickerSession.of(client).level() == mirror;
            var screen = FactoryControllerClient.pickerScreen(client, inventory, page.title());
            assert screen.getClass().getName().equals(PickerSession.SCREEN) && screen.getMenu() == client;
            var button = new com.simibubi.create.foundation.gui.widget.IconButton(8, 32, com.simibubi.create.foundation.gui.AllIcons.I_CONFIRM);
            button.withCallback(() -> { throw new AssertionError("Fluid picker still closes the player container"); });
            var confirm = screen.getClass().getDeclaredField("confirmButton");
            confirm.setAccessible(true);
            confirm.set(screen, button);
            FactoryControllerClient.bindFluidConfirm(screen, client);
            button.onClick(9, 33);
            client.setCarried(new ItemStack(active.item()));
            client.clicked(36, 0, net.minecraft.world.inventory.ClickType.PICKUP, null);
            assert client.ghostInventory.getStackInSlot(0).is(active.item()) && client.contentHolder.getFilter().isEmpty();
        } finally { buf.release(); }
        System.out.println("PASS: native FluidLogistics picker menu and screen, resolver, quick move, ghost click and cancel");
        assert FluidSettings.capture(after.panelAt(target)).equals(new FluidSettings(0, 0, -1, 0, false));
        var pick = new GaugeAction(1, 1, 0, GaugeAction.Kind.PICK_FILTER, target, target, 0, -1, "");
        // Only proxy samples are independent of Create's registered emptying recipes. TestHost has no recipe manager.
        var componentProxy = new ItemStack(active.item());
        componentProxy.set(net.minecraft.core.component.DataComponents.CUSTOM_NAME, net.minecraft.network.chat.Component.literal("changed"));
        assert "gauge_sample".equals(GaugeEditor.apply(after, pick, componentProxy, registries));
        assert after.panelAt(target).getFilter().isEmpty();
        assert GaugeEditor.apply(after, pick, new ItemStack(active.item()), registries).isEmpty();
        assert after.panelAt(target).getFilter().is(active.item());
        assert copy.panelAt(target).getAmount() == 0;
        after.release();
        System.out.println("PASS: nine typed fluid mirrors including blank gauges; 16000 target and 1000 output survive edit/reload");
        assert view.materials().stream().anyMatch(line -> line.item() == BuiltInRegistries.ITEM.get(Templates.ID) && line.paid() == 8);
        copy.publish();
        copy.start(Level.OVERWORLD, BlockPos.ZERO);
        var level = (FactoryLevel) copy.boards().iterator().next().getLevel();
        for (int i = 0; i < 42; i++) level.tickGauges(true);
        assert FactorySnapshot.status(copy, view).gauges().size() == 24;
        assert copy.boards().size() == 4 && copy.templates().size() == 2;
        copy.release();
        System.out.println("PASS: external mixed schematic -> full importer -> reload -> 42 native ticks (zero targets)");
    }

    private static FactoryWorld create(Block block, UUID network, RegistryAccess registries) {
        var world = new FactoryWorld(new TestHost(), network);
        assert world.setBlock(BlockPos.ZERO, block.defaultBlockState());
        var data = new CompoundTag();
        var slot = new CompoundTag();
        slot.put("Filter", new CompoundTag());
        slot.putInt("RecipeOutput", 1);
        data.put("top_left", slot);
        world.templateAt(BlockPos.ZERO).read(data, network, registries);
        world.publish();
        world.start(Level.OVERWORLD, BlockPos.ZERO);
        tick(world);
        return world;
    }
    private static void tick(FactoryWorld world) {
        var level = (FactoryLevel) panel(world).getWorld();
        for (int i = 0; i < 25; i++) level.tickGauges(false);
    }
    private static com.simibubi.create.foundation.blockEntity.behaviour.filtering.FilteringBehaviour panel(FactoryWorld world) {
        return world.templateAt(BlockPos.ZERO).slots.get(PanelSlot.TOP_LEFT);
    }
    private static Object address(FactoryWorld world) { return TemplateOrders.key(panel(world)); }
    private static Object lookup(UUID id, Object address) throws Exception {
        return Class.forName(Templates.ROOT + "Behaviour").getMethod("atAnyDimension", UUID.class, address.getClass()).invoke(null, id, address);
    }
}
