package dev.factorycontroller;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import com.simibubi.create.AllDataComponents;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock.PanelSlot;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;

/** No optional mods or fake add-on classes: exercise the real import and disk paths with unavailable dependencies. */
final class AddonCheck {
    private static final String DEMAND = "CreateImpDemandMode";
    private static final FactoryPanelPosition INPUT = new FactoryPanelPosition(BlockPos.ZERO, PanelSlot.TOP_LEFT);
    private static final FactoryPanelPosition OUTPUT = new FactoryPanelPosition(BlockPos.ZERO, PanelSlot.BOTTOM_LEFT);

    static void run(RegistryAccess registries, BlockState gauge, BlockState link) {
        assert SectionCells.device(gauge) && SectionCells.device(link);
        var host = new TestHost();
        var id = UUID.randomUUID();
        if (Boolean.getBoolean("checkFluidGauge")) nativeFluid(host, id, gauge, registries);
        if (System.getProperty("checkSchematic") != null) inspectSchematic(Path.of(System.getProperty("checkSchematic")));
        var world = new FactoryWorld(host, id);
        assert world.setBlock(BlockPos.ZERO, gauge) && world.enablePanel(INPUT) && world.enablePanel(OUTPUT);
        assert world.panelAt(INPUT).setFilter(new ItemStack(Items.STONE));
        assert world.panelAt(OUTPUT).setFilter(new ItemStack(Items.STONE_BRICKS));
        world.panelAt(OUTPUT).addConnection(INPUT);
        assert world.panelAt(OUTPUT).targetedBy.containsKey(INPUT);
        var template = new StructureTemplate();
        template.fillFromWorld(world.boardAt(BlockPos.ZERO).getLevel(), BlockPos.ZERO, new BlockPos(1, 1, 1), false, Blocks.AIR);
        var root = template.save(new CompoundTag());
        try {
            imports(host, registries, root);
        } catch (IOException error) { throw new AssertionError(error); }

        var saved = world.save(registries);
        var demand = saved.copy();
        output(demand).putBoolean(DEMAND, true);
        var before = demand.copy();
        var missing = new FactoryWorld(host, id, demand, registries);
        assert demand.equals(before) && !AddonPanels.canPublish(missing) && AddonPanels.canPublish(world);
        assert output(missing.save(registries)).getBoolean(DEMAND);
        var protectedGauge = new GaugeControls(FactorySnapshot.capture(missing, true)).gauge(OUTPUT);
        assert protectedGauge.demand() && !new GaugeControls(FactorySnapshot.capture(world, true)).gauge(OUTPUT).demand();
        var board = (FactoryWorldCheck.TestBoard) missing.boardAt(BlockPos.ZERO);
        var nativeWrite = new CompoundTag();
        AddonPanels.writeSlots(board, nativeWrite, registries);
        nativeWrite.getCompound("bottom_left").putBoolean(DEMAND, false); // Simulate Improve's disabled write.
        AddonPanels.written(board, nativeWrite);
        assert nativeWrite.getCompound("bottom_left").getBoolean(DEMAND) && !AddonPanels.canPublish(missing);
        missing.start(host.dimension(), BlockPos.ZERO);
        try {
            ((FactoryLevel) board.getLevel()).tickGauges(true);
            throw new AssertionError("Demand mode silently downgraded");
        } catch (AddonPanels.Unsupported rejected) { assert rejected.getMessage().equals("addon_improve"); }
        assert board.ticks == 0;
        missing.pause();
        board.panels.get(OUTPUT.slot()).active = false;
        AddonPanels.removed(board, OUTPUT.slot());
        assert missing.enablePanel(OUTPUT) && AddonPanels.canPublish(missing);
        assert !output(missing.save(registries)).getBoolean(DEMAND);
        missing.release();

        var fluid = saved.copy();
        var slot = output(fluid);
        slot.putString("CFLGaugeType", "fluidlogistics:fluid");
        var settings = new CompoundTag();
        settings.putInt("PromiseLimit", -1);
        settings.putInt("RestockThreshold", 300);
        settings.putInt("AdditionalStock", 1000);
        settings.putBoolean("EnhancementsVisible", true);
        settings.putInt("LastStored", 9999);
        slot.put("CFLResourceGauge", settings);
        var proxy = new CompoundTag();
        proxy.putString("id", "fluidlogistics:fluid_proxy/minecraft/water");
        proxy.putInt("count", 1);
        slot.put("Filter", proxy);
        // A physical cannon can omit the type but preserve a plain fluid proxy. An import
        // carries configuration only, never a promise, a request timer or a stock report.
        var config = new CompoundTag();
        AddonPanels.importSlot(slot, config);
        assert config.getString("CFLGaugeType").equals("fluidlogistics:fluid");
        assert config.getCompound("Filter").equals(proxy);
        var clean = config.getCompound("CFLResourceGauge");
        assert clean.getInt("RestockThreshold") == 300 && clean.getInt("PromiseLimit") == -1
                && clean.getBoolean("EnhancementsVisible") && !clean.contains("LastStored");
        var inferred = new CompoundTag();
        var onlyFilter = new CompoundTag();
        onlyFilter.put("Filter", proxy);
        AddonPanels.importSlot(onlyFilter, inferred);
        assert inferred.getString("CFLGaugeType").equals("fluidlogistics:fluid");
        assert !AddonPanels.forRead(fluid.getList("Blocks", Tag.TAG_COMPOUND).getCompound(0).getCompound("Board"))
                .getCompound("bottom_left").contains("CFLGaugeType");
        var quarantined = new FactoryWorld(host, id, fluid, registries);
        assert quarantined.panelAt(OUTPUT).getFilter().isEmpty() && !AddonPanels.canPublish(quarantined);
        var copy = output(quarantined.save(registries));
        assert copy.getCompound("Filter").equals(proxy) && copy.getCompound("CFLResourceGauge").equals(settings);
        copy.getCompound("CFLResourceGauge").putInt("LastStored", 0);
        assert output(quarantined.save(registries)).getCompound("CFLResourceGauge").equals(settings);
        quarantined.release();
        settings.putString("Untrusted", "not a resource field");
        rejectDisk(host, id, registries, fluid, "addon_fluid");
        var wide = saved.copy();
        output(wide).putInt("extra_gauges$CraftWidth", 5);
        var extended = new FactoryWorld(host, id, wide, registries);
        assert !AddonPanels.canPublish(extended) && output(extended.save(registries)).getInt("extra_gauges$CraftWidth") == 5;
        extended.release();
        output(demand).putInt(DEMAND, 1);
        rejectDisk(host, id, registries, demand, "addon_improve");
        var edge = output(saved).getList("TargetedBy", Tag.TAG_COMPOUND).getCompound(0);
        edge.putString("deployer$id", "deployer:stock_connection");
        var ordinary = new FactoryWorld(host, id, saved, registries);
        assert ordinary.panelAt(OUTPUT).targetedBy.containsKey(INPUT) && AddonPanels.canPublish(ordinary);
        ordinary.release();
        for (String mode : new String[]{"deployer:redstone", "deployer:numbers", "deployer:string", "extra_gauges:test"}) {
            edge.putString("deployer$id", mode);
            rejectDisk(host, id, registries, saved, "addon_extra");
        }
        edge.putInt("deployer$id", 1);
        rejectDisk(host, id, registries, saved, "addon_extra");
        edge.putString("deployer$id", "deployer:stock_connection");
        edge.put("deployer$path", new ListTag());
        rejectDisk(host, id, registries, saved, "addon_extra");
        world.release();
        if (Boolean.getBoolean("checkImprove")) NativeAddonCheck.run(registries, gauge);
        System.out.println("PASS: optional add-ons absent; imported slot guards, disk quarantine, same-position isolation, no fallback ticker");
    }

    // No mod loader: exercise the actual distribution's host hook and writer, not a mock behaviour.
    private static void inspectSchematic(Path file) {
        try {
            var root = SchematicReader.read(Files.readAllBytes(file));
            int templates = 0, boards = 0, ordinary = 0, fluid = 0, filtered = 0;
            for (int i = 0; i < root.count(); i++) {
                String type = root.palette().getCompound(root.state(i)).getString("Name");
                if (type.equals("createimp:template_panel")) templates++;
                if (!type.equals("create:factory_gauge")) continue;
                var data = root.data(i);
                AddonPanels.validateBoard(data);
                boards++;
                for (var slot : PanelSlot.values()) {
                    var raw = data.getCompound(slot.getSerializedName());
                    if (raw.isEmpty()) continue;
                    var clean = new CompoundTag();
                    AddonPanels.importSlot(raw, clean);
                    if (!clean.contains("CFLGaugeType")) { ordinary++; continue; }
                    fluid++;
                    assert !clean.contains("Freq") && !clean.getCompound("CFLResourceGauge").contains("LastStored");
                    assert clean.getCompound("Filter").equals(raw.getCompound("Filter"));
                    if (!clean.getCompound("Filter").isEmpty()) filtered++;
                }
            }
            assert boards > 0 && fluid > 0;
            System.out.printf("PASS: external schematic reader + sanitizer: boards=%d ordinary=%d fluid=%d filtered=%d templates=%d%n",
                    boards, ordinary, fluid, filtered, templates);
        } catch (IOException error) { throw new AssertionError(error); }
    }

    private static void nativeFluid(TestHost host, UUID id, BlockState gauge, RegistryAccess registries) {
        var world = new FactoryWorld(host, id);
        try {
            assert world.setBlock(BlockPos.ZERO, gauge);
            var board = world.boardAt(BlockPos.ZERO);
            var hooks = Class.forName("com.yision.fluidlogistics.content.logistics.factoryGauge.FactoryGaugeHostHooks");
            var add = hooks.getMethod("addPanelOfType", com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlockEntity.class,
                    PanelSlot.class, UUID.class, ResourceLocation.class);
            assert (boolean) add.invoke(null, board, OUTPUT.slot(), id, FluidGauges.TYPE);
            var panel = world.panelAt(OUTPUT);
            assert FluidGauges.extension(panel) && id.equals(panel.network);
            assert FluidGauges.TYPE.equals(panel.getClass().getMethod("gaugeTypeId").invoke(panel));
            assert !(boolean) add.invoke(null, board, OUTPUT.slot(), id, FluidGauges.TYPE);
            var data = new CompoundTag();
            panel.write(data, registries, false);
            var raw = data.getCompound("bottom_left");
            assert raw.getString("CFLGaugeType").equals("fluidlogistics:fluid") && raw.contains("CFLResourceGauge");
            var clean = new CompoundTag();
            AddonPanels.importSlot(raw, clean);
            assert clean.contains("CFLGaugeType") && !clean.getCompound("CFLResourceGauge").contains("LastStored");
            System.out.println("PASS: FluidLogistics native addPanelOfType, duplicate rejection and live writer -> import sanitizer");
        } catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
        finally { world.release(); }
    }

    private static CompoundTag output(CompoundTag world) {
        return world.getList("Blocks", Tag.TAG_COMPOUND).getCompound(0).getCompound("Board").getCompound("bottom_left");
    }

    private static void rejectDisk(TestHost host, UUID id, RegistryAccess registries, CompoundTag disk, String key) {
        try {
            new FactoryWorld(host, id, disk, registries).release();
            throw new AssertionError("Lost unsupported saved add-on data");
        } catch (AddonPanels.Unsupported rejected) { assert key.equals(rejected.getMessage()); }
    }

    private static void imports(TestHost host, RegistryAccess registries, CompoundTag root) throws IOException {
        Path uploads = Files.createTempDirectory(Path.of(".").toAbsolutePath().normalize(), "addon-");
        Path file = Files.createDirectory(uploads.resolve("Owner")).resolve("gauge.nbt");
        var paper = new ItemStack(BuiltInRegistries.ITEM.get(ResourceLocation.parse("create:schematic")));
        paper.set(AllDataComponents.SCHEMATIC_OWNER, "Owner");
        paper.set(AllDataComponents.SCHEMATIC_FILE, "gauge.nbt");
        var id = UUID.randomUUID();
        var board = root.getList("blocks", Tag.TAG_COMPOUND).getCompound(0).getCompound("nbt");
        var slot = board.getCompound("bottom_left");
        class Import {
            FactoryImporter.Result load() throws IOException {
                NbtIo.writeCompressed(root, file);
                return FactoryImporter.load(host, id, paper, "Owner", registries, uploads);
            }
            void reject(String key) throws IOException {
                var result = load();
                assert result.world() == null && key.equals(result.error()) : result;
            }
        }
        var test = new Import();
        try {
            slot.putBoolean(DEMAND, false);
            slot.put("TargetedByExtra", new ListTag());
            var edge = slot.getList("TargetedBy", Tag.TAG_COMPOUND).getCompound(0);
            edge.putString("deployer$id", "deployer:stock_connection");
            var plain = test.load();
            assert plain.world() != null && plain.world().panelAt(OUTPUT).targetedBy.containsKey(INPUT) : plain;
            plain.world().release();
            for (String mode : new String[]{"deployer:redstone", "deployer:numbers", "deployer:string"}) {
                edge.putString("deployer$id", mode);
                test.reject("addon_extra");
            }
            edge.putBoolean("deployer$id", false);
            test.reject("addon_extra");
            edge.remove("deployer$id");
            edge.putString("deployer$path", "");
            test.reject("addon_extra");
            edge.remove("deployer$path");
            slot.putBoolean(DEMAND, true);
            var config = new CompoundTag();
            AddonPanels.importSlot(slot, config);
            assert config.size() == 1 && config.getBoolean(DEMAND);
            test.reject("addon_improve");
            slot.putByte(DEMAND, (byte) 2);
            test.reject("addon_improve");
            slot.remove(DEMAND);
            slot.putString("CFLGaugeKind", "fluid");
            test.reject("addon_fluid");
            slot.remove("CFLGaugeKind");
            slot.put("CFLResourceGauge", new CompoundTag());
            test.reject("addon_fluid");
            slot.remove("CFLResourceGauge");
            var original = slot.getCompound("Filter");
            var proxy = new CompoundTag();
            proxy.putString("id", "fluidlogistics:fluid_proxy/minecraft/water");
            proxy.putInt("count", 1);
            slot.put("Filter", proxy);
            test.reject("addon_fluid"); // no installed mod: never publish a plain fallback
            slot.putString("CFLGaugeType", "fluidlogistics:fluid");
            test.reject("addon_fluid");
            proxy.put("components", new CompoundTag());
            try {
                AddonPanels.importSlot(slot, new CompoundTag());
                throw new AssertionError("Accepted component-bearing fluid proxy");
            } catch (AddonPanels.Unsupported expected) { assert expected.getMessage().equals("addon_fluid"); }
            slot.remove("CFLGaugeType");
            slot.put("Filter", original);
            slot.putInt("extra_gauges$CraftWidth", 4);
            test.reject("addon_extra");
            slot.remove("extra_gauges$CraftWidth");
            var custom = new CompoundTag();
            custom.putString("bottom_left", "extra_gauges:passive");
            board.put("CustomPanels", custom);
            test.reject("addon_extra");
            board.remove("CustomPanels");
            slot.getList("TargetedByExtra", Tag.TAG_COMPOUND).add(new CompoundTag());
            test.reject("addon_extra");
            root.getList("palette", Tag.TAG_COMPOUND).getCompound(0).putString("Name", "createimp:template_panel");
            test.reject("invalid"); // Unregistered block, irrespective of namespace.
        } finally {
            Files.deleteIfExists(file);
            Files.deleteIfExists(file.getParent());
            Files.deleteIfExists(uploads);
        }
    }
}
