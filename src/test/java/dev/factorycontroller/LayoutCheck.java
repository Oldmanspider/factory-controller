package dev.factorycontroller;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.simibubi.create.content.equipment.blueprint.BlueprintItem;
import com.simibubi.create.content.logistics.packagerLink.LogisticallyLinkedBehaviour;
import com.simibubi.create.content.schematics.SchematicAndQuillItem;
import com.simibubi.create.content.schematics.SchematicItem;
import dev.factorycontroller.LayoutAction.Kind;
import dev.factorycontroller.LayoutBook.Layout;
import io.netty.buffer.Unpooled;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.storage.DimensionDataStorage;
import net.neoforged.fml.ModList;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.fml.loading.LoadingModList;
import net.neoforged.neoforge.common.IOUtilities;
import net.neoforged.neoforge.common.extensions.IMenuTypeExtension;

/** Runs in a disposable JVM, never in the player's world. No game window, fake networking or live mod loading. */
@SuppressWarnings("deprecation")
public final class LayoutCheck {
    private static RegistryAccess registries;
    private static Item schematic;
    private static final List<Item> rejects = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        if (!LayoutCheck.class.desiredAssertionStatus()) throw new IllegalStateException("Enable assertions (-ea)");
        bootstrap();
        var probes = new ArrayList<String>();
        AddonCompatibility.FLUID.check(null, "absent", () -> { throw new AssertionError("Loaded absent mod"); });
        AddonCompatibility.FLUID.check("99.0-fixture", "resolver", () -> probes.add("bound"));
        assert probes.equals(List.of("bound"));
        try {
            AddonCompatibility.IMPROVE.check("99.1-fixture", "moveTo", () -> { throw new NoSuchMethodException("missingSlot"); });
            throw new AssertionError("Missing ABI accepted");
        } catch (IllegalStateException expected) {
            for (String part : List.of("createimp", "99.1-fixture", "1.4.5", "moveTo", "missingSlot"))
                assert expected.getMessage().contains(part);
        }
        System.out.println("PASS: missing addon skipped, new version probed, incompatible member identified");
        testScreenAndCodec();
        testMenus();
        testUpgrade();
        FactoryWorldCheck.run(registries, schematic);
        TuningCheck.run(registries);
        try {
            testDisk();
            RecoveryCheck.run(registries, schematic);
        } finally {
            // This disposable JVM started Minecraft's non-daemon disk worker, not a running server.
            net.minecraft.Util.shutdownExecutors();
        }
        pickerButton(); // Starts the NeoForge event bus; keep last in this disposable process.
        System.out.println("PASS: layout, slot, menu and persistence checks");
    }

    private static void bootstrap() {
        FMLPaths.loadAbsolutePaths(Path.of("").toAbsolutePath());
        LoadingModList.of(List.of(), List.of(), List.of(), List.of(), Map.of());
        ModList.of(List.of(), List.of());
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        // Provide the handful of registrations normally made by the loader.
        for (var registry : List.of(BuiltInRegistries.REGISTRY, BuiltInRegistries.ITEM, BuiltInRegistries.MENU,
                BuiltInRegistries.BLOCK_ENTITY_TYPE))
            ((MappedRegistry<?>) registry).unfreeze();
        schematic = Registry.register(BuiltInRegistries.ITEM, "create:schematic", new SchematicItem(new Item.Properties()));
        rejects.add(Items.STONE);
        rejects.add(Registry.register(BuiltInRegistries.ITEM, "create:empty_schematic", new Item(new Item.Properties())));
        // Constructing BlueprintItem links BlueprintEntity, which requires Create's game-time access transformer.
        // Verify the real class hierarchy without initializing it, then exercise that id with a plain Item.
        assert BlueprintItem.class.getSuperclass() == Item.class;
        assert !SchematicItem.class.isAssignableFrom(BlueprintItem.class);
        rejects.add(Registry.register(BuiltInRegistries.ITEM, "create:crafting_blueprint", new Item(new Item.Properties())));
        rejects.add(Registry.register(BuiltInRegistries.ITEM, "create:schematic_and_quill", new SchematicAndQuillItem(new Item.Properties())));
        var id = ResourceLocation.parse("factory_controller:factory_controller");
        Registry.register(BuiltInRegistries.MENU, id, IMenuTypeExtension.create(FactoryControllerMenu::new));
        Registry.register(BuiltInRegistries.MENU, "factory_controller:panel_picker", IMenuTypeExtension.create(PickerSession::client));
        Registry.register(BuiltInRegistries.BLOCK_ENTITY_TYPE, id,
                BlockEntityType.Builder.of(FactoryControllerBlockEntity::new, Blocks.BARREL).build(null));
        BuiltInRegistries.ITEM.freeze();
        BuiltInRegistries.MENU.freeze();
        BuiltInRegistries.BLOCK_ENTITY_TYPE.freeze();
        registries = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
    }

    private static FactoryControllerBlockEntity controller() {
        return new FactoryControllerBlockEntity(BlockPos.ZERO, Blocks.BARREL.defaultBlockState());
    }

    private static void testScreenAndCodec() {
        assert FactoryControllerScreen.hit(25, 31, 0, 0).kind() == Kind.NEW;
        assert FactoryControllerScreen.hit(172, 112, 0, 0) == null;
        assert FactoryControllerScreen.hit(60, 30, 0, 1).kind() == Kind.EDIT;
        assert FactoryControllerScreen.hit(165, 30, 0, 1).kind() == Kind.DELETE;
        assert FactoryControllerScreen.hit(25, 50, 0, 1).kind() == Kind.NEW;
        assert FactoryControllerScreen.hit(25, 48, 20, 2).kind() == Kind.NEW;
        assert FactoryControllerScreen.hit(25, 106, 0, 4) == null;
        var buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), registries);
        try {
            var action = new LayoutAction(3, 189L, Kind.DONE, 0, 15, "黄铜生产线");
            LayoutAction.CODEC.encode(buf, action);
            assert LayoutAction.CODEC.decode(buf).equals(action);
            var response = new LayoutAction.State(3, 200L, 7, List.of("黄铜生产线", "备用"), "changed", true);
            LayoutAction.State.CODEC.encode(buf, response);
            assert LayoutAction.State.CODEC.decode(buf).equals(response) && buf.readableBytes() == 0;
        } finally { buf.release(); }
        System.out.println("PASS: list clicks, scrolling, confirmation hitbox and rename packet");
    }

    private static void previewControls(FactoryControllerMenu client) {
        assert client.slots.size() == 37;
        var screen = new FactoryControllerScreen(client, new Inventory(null), net.minecraft.network.chat.Component.empty());
        for (var size : List.of(new int[] {320, 240}, new int[] {853, 479}, new int[] {164, 118})) {
            int w = size[0], h = size[1];
            screen.width = w;
            screen.height = h;
            var panel = PreviewTools.Panel.fit(w, h);
            assert panel.x() >= 0 && panel.y() >= 30 && panel.y() + 100 * panel.scale() < h - 23;
            assert panel.hit(client.slots, panel.x(), panel.y()) == null;
            for (int i = 0; i < 36; i++) {
                double x = panel.x() + (16 + i % 9 * 18) * panel.scale();
                double y = panel.y() + (i >= 27 ? 84 : 26 + i / 9 * 18) * panel.scale();
                var slot = panel.hit(client.slots, x, y);
                assert slot == client.getSlot(i + 1) && slot.getContainerSlot() == (i + 9) % 36;
                assert panel.hit(client.slots, x + 9 * panel.scale(), y) == null;
            }
            assert PreviewTools.button(w, h, w - 40, 8, false) == PreviewTools.Button.MATERIALS;
            assert PreviewTools.button(w, h, w - 26, 8, true) == null && FactoryPreview.back(w, w - 26, 8);
            // JEI 19.76.1.484: even when the item grid has no room, the bottom row
            // can still hold search + a 20x20 config button inset six pixels from the edge.
            assert PreviewTools.button(w, h, w - 40, h - 17, false) == PreviewTools.Button.EDIT;
            assert PreviewTools.button(w, h, w - 12, h - 17, false) == PreviewTools.Button.PICK;
            assert PreviewTools.button(w, h, w - 12, h - 17, true) == null;
            int normalWidth = screen.getXSize(), normalHeight = screen.getYSize();
            client.previewing = true;
            int rightSpace = w - (screen.getGuiLeft() + screen.getXSize());
            if (rightSpace >= 32) {
                for (int x = w - 26; x < w - 6; x++) for (int y = h - 26; y < h - 6; y++)
                    assert PreviewTools.button(w, h, x, y, false) != PreviewTools.Button.PICK
                            : "JEI config overlaps block picker at " + x + "," + y + " in " + w + "x" + h;
            }
            assert rightSpace == 0 && screen.getGuiLeft() == 0 && screen.getGuiTop() == 0 && screen.getYSize() == h;
            client.previewing = false;
            assert screen.getXSize() == normalWidth && screen.getYSize() == normalHeight;
        }
        var press = new PreviewTools.Stroke(50, 60, 0, 10L, null);
        assert !press.moved(52, 62) && press.moved(53, 61);
    }

    private static void deliver(FactoryControllerMenu client, long parent, FactorySnapshot.Update update) {
        var sender = new PreviewStream.Sender(update, registries, parent, java.util.Map.of(), java.util.Map.of());
        assert sender.send(1, new PreviewStream.Budget(), part -> client.accept(part, registries));
    }

    private static FactoryControllerMenu view(FactoryNetworks data, FactoryControllerBlockEntity be, Layout selection, Inventory inventory) {
        var page = new FactoryControllerMenu.Page(be, data.book(be.frequency()), selection, 0);
        var server = page.createMenu(1, inventory, null);
        var buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), registries);
        try {
            page.writeClientSideData(server, buf);
            var client = new FactoryControllerMenu(1, new Inventory(null), buf);
            assert buf.readableBytes() == 0 && client.names.equals(server.names);
            assert client.editing == server.editing;
            assert client.savedRow() == (selection != null && selection.world() != null);
            assert client.revision == server.revision && client.hasWorld() == server.hasWorld();
            client.navigating = true;
            client.accept(new LayoutAction.State(1, 42, 0, server.names, "", false));
            assert client.navigating && client.revision == 42;
            client.accept(new LayoutAction.State(1, 43, 0, server.names, "changed", true));
            assert !client.navigating && client.revision == 43 && client.message.equals("changed");
            if (client.editing) {
                previewControls(client);
                client.previewing = true;
                client.viewId = 9;
                client.accept(new LayoutAction.Progress(1, 43, 9, 20));
                client.accept(new LayoutAction.Progress(1, 42, 9, 100));
                client.accept(new LayoutAction.Progress(1, 43, 8, 100));
                client.accept(new LayoutAction.Progress(1, 43, 0, 30));
                assert client.materialPercent == 20 && client.importPercent == -1;
                var frame = FactorySnapshot.capture(null, true);
                client.expectPreview();
                assert client.loadingPercent() == 0 && client.quickMoveStack(null, 0).isEmpty();
                var first = new PreviewStream.Sender(new FactorySnapshot.Update(1, 9, true, frame, 43, 1),
                        registries, 0, java.util.Map.of(), java.util.Map.of());
                assert first.send(1, new PreviewStream.Budget(), p -> client.accept(new PreviewStream.Part(
                        p.menu(), p.view(), p.revision(), p.id(), p.parent(), 0, 1, 2, p.bytes()), registries));
                client.updateLoading();
                assert client.preview != null && client.previewFullRevision == -1 && client.loadingPercent() == 50;
                client.accept(new LayoutAction.State(1, 44, 0, server.names, "", false));
                assert client.preview == null && client.loadingPercent() == 0;
                assert client.materialPercent == -1;
                client.resetStream();
                assert client.loadingPercent() == -1;
                client.revision = 43; // independent established-baseline cases below
                deliver(client, 0, new FactorySnapshot.Update(1, 9, true, frame, 43, 6));
                var initial = client.preview;
                assert initial != null && initial.cells().isEmpty();
                client.accept(new LayoutAction.State(1, 44, 0, server.names, "", false));
                deliver(client, 6, new FactorySnapshot.Update(1, 8, true, frame, 44, 7));
                deliver(client, 6, new FactorySnapshot.Update(1, 9, true, frame, 43, 8));
                deliver(client, 0, new FactorySnapshot.Update(1, 9, true, frame, 44, 5));
                assert client.preview == initial && client.previewRevision == 43 && client.revision == 44;
                deliver(client, 6, new FactorySnapshot.Update(1, 9, true, frame, 44, 10));
                var next = client.preview;
                assert next != initial && client.previewFullRevision == 44 && client.gaugeAckRevision == -1;
                deliver(client, 6, new FactorySnapshot.Update(1, 9, true, frame, 44, 10, true));
                deliver(client, 10, new FactorySnapshot.Update(1, 8, true, frame, 44, 11, true));
                assert client.preview == next && client.gaugeAckRevision == -1;
                deliver(client, 10, new FactorySnapshot.Update(1, 9, true, frame, 44, 12, true));
                assert client.preview != next && client.gaugeAckRevision == 44;
                var materials = MaterialPlan.error("missing_materials");
                var quote = new LayoutAction.Plan(1, 44, 1, materials);
                client.accept(quote);
                assert client.plan == null;
                // A wrong parent fails this view. Queued bytes with a new parent must not revive it.
                deliver(client, 10, new FactorySnapshot.Update(1, 9, true, frame, 44, 13));
                assert !client.previewing && client.preview == null && client.message.equals("preview_interrupted");
                deliver(client, 0, new FactorySnapshot.Update(1, 9, true, frame, 44, 14));
                assert client.preview == null && client.previewFullRevision == -1;
                client.previewing = false;
                client.accept(new LayoutAction.Plan(1, 43, 1, materials));
                client.accept(new LayoutAction.Plan(9, 44, 1, materials));
                assert client.plan == null;
                client.accept(quote);
                assert client.plan == quote;
                client.accept(new LayoutAction.State(1, 45, 0, server.names, "", false));
                assert client.plan == null;
                client.accept(new LayoutAction.Plan(1, 45, 1, materials));
                assert client.plan == null;
            }
            assert server.slots.size() == (selection == null ? 0 : 37) && client.slots.size() == server.slots.size();
        } finally { buf.release(); }
        return server;
    }

    private static void pickerButton() {
        FactoryControllerClient.registerScreens(new net.neoforged.neoforge.client.event.RegisterMenuScreensEvent(new java.util.HashMap<>()));
        var inv = new Inventory(null);
        var picker = new VirtualPanelPicker(8, inv, null);
        var screen = new com.simibubi.create.content.logistics.factoryBoard.FactoryPanelSetItemScreen(
                picker, inv, net.minecraft.network.chat.Component.empty());
        var texture = com.simibubi.create.foundation.gui.AllGuiTextures.FACTORY_GAUGE_SET_ITEM;
        var confirm = new com.simibubi.create.foundation.gui.widget.IconButton(screen.getGuiLeft() + texture.getWidth() - 40,
                screen.getGuiTop() + texture.getHeight() - 25, (g, x, y) -> {});
        confirm.withCallback(() -> { throw new AssertionError("Picker confirm still calls LocalPlayer.closeContainer"); });
        picker.ghostInventory.setStackInSlot(0, new ItemStack(Items.OAK_PLANKS));
        var bus = net.neoforged.neoforge.common.NeoForge.EVENT_BUS;
        bus.start(); // The standalone JVM does not start the game bus.
        bus.post(new net.neoforged.neoforge.client.event.ScreenEvent.Init.Post(screen, List.of(confirm), w -> {}, w -> {}));
        confirm.onClick(confirm.getX() + 1, confirm.getY() + 1);
        var escape = new net.neoforged.neoforge.client.event.ScreenEvent.KeyPressed.Pre(screen, 256, 0, 0);
        bus.post(escape);
        assert escape.isCanceled();
        var session = PickerSession.of(picker);
        assert session.selection(VirtualPanelPicker.CONFIRM).is(Items.OAK_PLANKS);
        assert session.selection(VirtualPanelPicker.CANCEL).isEmpty() && session.selection(-1).isEmpty();
        picker.ghostInventory.setStackInSlot(0, ItemStack.EMPTY);
        assert session.selection(VirtualPanelPicker.CONFIRM).isEmpty();
        System.out.println("PASS: native virtual picker confirm no longer closes the player container");
    }

    private static void testMenus() {
        var host = new TestHost();
        var data = new FactoryNetworks(host);
        var be = controller();
        var book = data.book(be.frequency());
        var inv = new Inventory(null);
        var overview = view(data, be, null, inv);
        assert overview.names.isEmpty() && overview.quickMoveStack(null, 0).isEmpty();
        var first = new Layout();
        var editor = view(data, be, first, inv);
        var slot = editor.getSlot(0);
        assert slot.x == 16 && slot.y == 24 && editor.getSlot(28).y == 164;
        assert first.getSlots() == 1 && slot.mayPlace(new ItemStack(schematic));
        for (Item type : rejects) {
            var invalid = new ItemStack(type);
            inv.setItem(9, invalid);
            assert !slot.mayPlace(invalid) && editor.quickMoveStack(null, 1).isEmpty();
            assert slot.safeInsert(invalid).is(type);
            assert inv.getItem(9) == invalid && !slot.hasItem() && book.entries().isEmpty();
        }
        inv.setItem(9, new ItemStack(schematic));
        assert editor.quickMoveStack(null, 1).is(schematic) && inv.getItem(9).isEmpty();
        assert overview.staleOverview();
        assert first.getStackInSlot(0).is(schematic) && book.entries().equals(List.of(first));
        editor.apply(null, new LayoutAction(1, first.contentVersion(), LayoutAction.Kind.VIEW, 3, 0, ""));
        assert editor.previewing && editor.viewId == 3;
        var resumed = editor.returnToPreview(8, "");
        var resumedMenu = resumed.createMenu(9, inv, null);
        assert resumedMenu.previewing && resumedMenu.viewId == 1 && !resumedMenu.getSlot(0).mayPickup(null);
        var wire = new RegistryFriendlyByteBuf(Unpooled.buffer(), registries);
        try {
            resumed.writeClientSideData(resumedMenu, wire);
            var client = new FactoryControllerMenu(9, new Inventory(null), wire);
            assert client.fromPicker == 8 && client.previewing && client.viewId == resumedMenu.viewId && wire.readableBytes() == 0;
            assert client.preview == null && client.previewFullRevision == -1 && client.loadingPercent() == 0;
            var frame = FactorySnapshot.capture(first.world(), true);
            deliver(client, 0, new FactorySnapshot.Update(1, 1, true, frame, client.revision, 1));
            assert client.preview == null;
            deliver(client, 0, new FactorySnapshot.Update(9, 1, true, frame, client.revision, 1));
            assert client.preview != null && client.previewFullRevision == first.contentVersion();
        } finally { wire.release(); }
        System.out.println("PASS: picker return resumes original layout under a fresh menu id and rejects old frames");
        editor.apply(null, new LayoutAction(1, first.contentVersion(), LayoutAction.Kind.BACK, 2, 0, ""));
        assert editor.previewing && !slot.mayPickup(null);
        editor.apply(null, new LayoutAction(1, first.contentVersion(), LayoutAction.Kind.BACK, 3, 0, ""));
        assert !editor.previewing && slot.mayPickup(null);
        assert slot.safeInsert(new ItemStack(schematic)).is(schematic) && slot.getItem().getCount() == 1;
        book.rename(first, "装配一线");
        long initial = first.nameVersion();
        book.rename(first, "改名");
        book.rename(first, "装配一线");
        assert first.nameVersion() == initial + 2;
        assert book.beginImport(1) && !book.beginImport(40) && book.beginImport(41);
        CompoundTag before = new CompoundTag();
        be.write(before, registries, false);
        assert before.hasUUID("Freq") && !before.contains("FactoryLayouts") && !before.contains("Networks");
        var peer = new FactoryControllerBlockEntity(new BlockPos(200, 55, -414), Blocks.BARREL.defaultBlockState());
        assert !peer.frequency().equals(be.frequency());
        assert view(data, peer, null, inv).names.isEmpty();
        peer.read(before, registries, false);
        assert book == data.book(peer.frequency());
        var peerOverview = view(data, peer, null, inv);
        assert !peerOverview.staleOverview() && peerOverview.names.equals(List.of("装配一线"));
        var persistent = data.save(new CompoundTag(), registries);
        var occupied = FactoryNetworks.load(host, persistent, registries);
        assert occupied.book(peer.frequency()).entries().getFirst().getStackInSlot(0).is(schematic);
        occupied.stop();
        var shared = view(data, peer, first, inv);
        assert shared.getSlot(0).getItem() == slot.getItem();
        assert shared.quickMoveStack(null, 0).is(schematic);
        assert peerOverview.staleOverview();
        assert !slot.hasItem() && editor.quickMoveStack(null, 0).isEmpty() && inv.getItem(8).is(schematic);
        assert book.entries().equals(List.of(first)) && first.name().equals("装配一线");
        peer.getBehaviour(LogisticallyLinkedBehaviour.TYPE).freqId = UUID.randomUUID();
        assert !shared.bound() && !shared.getSlot(0).mayPlace(new ItemStack(schematic));
        assert !shared.getSlot(0).mayPickup(null);
        assert shared.quickMoveStack(null, 36).isEmpty() && inv.getItem(8).is(schematic);
        assert view(data, peer, null, inv).names.isEmpty() && editor.bound();
        var after = data.save(new CompoundTag(), registries);
        var accounts = after.getList("Networks", Tag.TAG_COMPOUND);
        assert accounts.size() == 1;
        var saved = accounts.getCompound(0).getList("FactoryLayouts", Tag.TAG_COMPOUND).getCompound(0);
        assert !saved.contains("Item") && saved.getString("Name").equals("装配一线");
        data.stop();
        data = FactoryNetworks.load(host, after, registries);
        var restored = controller();
        restored.read(before, registries, false);
        book = data.book(restored.frequency());
        var loaded = book.entries().getFirst();
        assert loaded.getStackInSlot(0).isEmpty() && loaded.name().equals("装配一线");
        assert view(data, restored, null, inv).names.equals(List.of("装配一线"));
        var empty = view(data, restored, loaded, inv);
        assert empty.names.equals(List.of("装配一线")) && empty.quickMoveStack(null, 0).isEmpty();
        assert empty.getSlot(0).safeTake(1, 1, null).isEmpty();
        var sync = new CompoundTag();
        restored.write(sync, registries, true);
        assert !sync.contains("FactoryLayouts") && sync.getUUID("Freq").equals(before.getUUID("Freq"));
        var second = new Layout();
        var next = view(data, restored, second, inv);
        assert next.getSlot(0).safeInsert(inv.removeItemNoUpdate(8)).isEmpty();
        assert next.getSlot(0).hasItem() && book.entries().size() == 2;
        var taken = next.getSlot(0).safeTake(1, 1, null);
        assert taken.is(schematic) && taken.getCount() == 1 && second.getStackInSlot(0).isEmpty();
        assert book.entries().equals(List.of(loaded, second));
        assert next.getSlot(0).safeInsert(taken).isEmpty();
        book.move(second, 0);
        assert book.entries().getFirst() == second;
        List<ItemStack> returned = new ArrayList<>();
        book.remove(second, List::of, returned::add);
        assert !next.bound() && !next.getSlot(0).mayPlace(new ItemStack(schematic));
        book.remove(second, List::of, returned::add);
        book.remove(loaded, List::of, returned::add);
        assert returned.size() == 1 && returned.getFirst().is(schematic) && returned.getFirst().getCount() == 1;
        assert book.entries().isEmpty() && !book.available(second);
        data.stop();
        System.out.println("PASS: shared physical slot, menu sync, shift/normal clicks, retune revokes access, one refund");
    }

    private static void testUpgrade() throws Exception {
        var host = new TestHost();
        var data = FactoryNetworks.factory(host, Files.createTempDirectory(Path.of("."), "upgrade-check-"), registries).constructor().get();
        var terminal = controller();
        var freq = terminal.frequency();
        // A 0.1.0 layout marker does not represent a second, recoverable schematic.
        var legacy = new CompoundTag();
        legacy.put("FactoryLayout", new ItemStack(schematic).save(registries));
        legacy.putUUID("Freq", freq);
        terminal.read(legacy, registries, false);
        terminal.migrate(data, "overworld/001", registries);
        var book = data.book(freq);
        assert book.size() == 1 && book.entries().getFirst().getStackInSlot(0).isEmpty();
        var old = new CompoundTag();
        old.putUUID("Freq", freq);
        var rows = new net.minecraft.nbt.ListTag();
        for (int i = 0; i < LayoutBook.MAX_ENTRIES; i++) {
            var row = new CompoundTag();
            row.putString("Name", "old " + i);
            row.put("Item", new ItemStack(schematic).save(registries));
            rows.add(row);
        }
        old.put("FactoryLayouts", rows);
        var another = controller();
        another.read(old, registries, false);
        assert !another.saveCustomOnly(registries).getList("FactoryLayouts", Tag.TAG_COMPOUND).isEmpty();
        another.migrate(data, "nether/002", registries);
        assert !another.saveCustomOnly(registries).contains("FactoryLayouts");
        assert book.size() == 33 && book.full();
        var snapshot = data.save(new CompoundTag(), registries);
        data.stop();
        var restarted = FactoryNetworks.load(host, snapshot, registries);
        another.read(old, registries, false);
        another.migrate(restarted, "nether/002", registries);
        assert restarted.book(freq).size() == 33;
        assert restarted.book(freq).entries().stream().filter(l -> l.getStackInSlot(0).is(schematic)).count() == 32;
        restarted.stop();
        System.out.println("PASS: old terminals merge by frequency, no legacy duplication or overflow truncation");
    }

    private static void testDisk() throws Exception {
        var host = new TestHost();
        Path directory = Files.createTempDirectory(Path.of("."), "network-check-");
        Path path = directory.resolve("networks.dat");
        var factory = new SavedData.Factory<>(() -> FactoryNetworks.fresh(host, path),
                (tag, provider) -> FactoryNetworks.load(host, tag, provider));
        var storage = new DimensionDataStorage(directory.toFile(), null, registries);
        var data = storage.computeIfAbsent(factory, "networks");
        UUID frequency = UUID.randomUUID();
        var row = new Layout();
        row.setStackInSlot(0, new ItemStack(schematic));
        data.book(frequency).keep(row);
        data.tick();
        storage.save();
        IOUtilities.waitUntilIOWorkerComplete();
        assert Files.size(path) > 0 && !FactoryNetworks.fresh(host, path).available();
        data.tick();
        storage.save();
        IOUtilities.waitUntilIOWorkerComplete();
        data.stop();
        var reopened = new DimensionDataStorage(directory.toFile(), null, registries).computeIfAbsent(factory, "networks");
        assert reopened.available();
        reopened.tick();
        assert reopened.book(frequency).world(0).gameTime() == 3;
        assert reopened.book(frequency).entries().getFirst().getStackInSlot(0).is(schematic);
        IOUtilities.waitUntilIOWorkerComplete();
        reopened.stop();
        System.out.println("PASS: NeoForge SavedData disk write and reload, refuse empty fallback on existing file");
    }
}
