package dev.factorycontroller;

import java.util.List;
import java.util.UUID;

import com.simibubi.create.Create;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBehaviour;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock.PanelSlot;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition;
import com.simibubi.create.content.logistics.filter.FilterItem;
import com.simibubi.create.content.redstone.link.RedstoneLinkBlock;
import com.simibubi.create.foundation.blockEntity.behaviour.ValueSettingsBehaviour.ValueSettings;
import dev.factorycontroller.GaugeAction.Kind;
import io.netty.buffer.Unpooled;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.component.DyedItemColor;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.AttachFace;
import net.neoforged.neoforge.items.ItemStackHandler;

/** Real Create panels, isolated host, real material settlement; every rejection checks the whole transaction. */
final class GaugeEditCheck {
    private static final FactoryPanelPosition A = key(0), B = key(1), RADIO = key(2);
    private static final FactoryPanelPosition EXTRA = new FactoryPanelPosition(A.pos(), PanelSlot.BOTTOM_RIGHT);
    private final RegistryAccess registries;
    private final TestHost host = new TestHost();
    private final UUID frequency = UUID.randomUUID();
    private final ItemStackHandler bag = new ItemStackHandler(1);
    private LayoutBook book = new LayoutBook(host, frequency, () -> {});
    private LayoutBook.Layout row = new LayoutBook.Layout();

    private static FactoryPanelPosition key(int x) { return new FactoryPanelPosition(BlockPos.ZERO.east(x), PanelSlot.TOP_LEFT); }

    static void run(RegistryAccess registries, BlockState gauge, BlockState link, Item paper) {
        var check = new GaugeEditCheck(registries, paper);
        check.edit(gauge, link);
        check.book.releaseWorlds();
        check = new GaugeEditCheck(registries, paper);
        check.legacy(gauge);
        check.book.releaseWorlds();
        check = new GaugeEditCheck(registries, paper);
        check.wall(gauge, link);
        check.book.releaseWorlds();
        System.out.println("PASS: paused native gauge settings, graph, radio, crafting locks, transaction veto and mixed legacy receipts");
    }

    private GaugeEditCheck(RegistryAccess registries, Item paper) {
        this.registries = registries;
        row.setStackInSlot(0, new ItemStack(paper));
        book.keep(row);
    }

    private GaugeAction action(Kind kind, FactoryPanelPosition target, FactoryPanelPosition source, int value) {
        return new GaugeAction(1, 1, row.contentVersion(), kind, target, source, value, -1, "");
    }

    private GaugeAction sample(Kind kind, FactoryPanelPosition target, int index) {
        return new GaugeAction(1, 1, row.contentVersion(), kind, target, target, index, 8, "");
    }

    private void ok(Kind kind, FactoryPanelPosition target, int value) {
        check(action(kind, target, target, value), ItemStack.EMPTY, "");
    }

    private void wire(Kind kind, FactoryPanelPosition target, FactoryPanelPosition source, int amount, String error) {
        check(action(kind, target, source, amount), ItemStack.EMPTY, error);
    }

    private void slider() {
        var model = new GaugeControls(FactorySnapshot.capture(row.world(), true));
        var click = new GaugeControls.Press(4, 7, 1, B, row.contentVersion());
        assert !click.opensSlider(4, B, model.gauge(B)) && click.opensSlider(5, B, model.gauge(B));
        assert !click.opensSlider(6, null, model.gauge(B)) && !click.opensSlider(6, A, model.gauge(B));
        assert !click.opensSlider(6, B, model.gauge(A)) && !click.opensSlider(6, B, null);
        assert !new GaugeControls.Press(4, 7, 0, B, row.contentVersion()).opensSlider(6, B, model.gauge(B));
        check(action(Kind.SETTINGS, EXTRA, EXTRA, 0), ItemStack.EMPTY, "changed"); // blank
        for (int invalid : new int[]{-1, 101, 127, 229, 256, Integer.MAX_VALUE}) {
            try { action(Kind.SETTINGS, B, B, invalid); throw new AssertionError("Accepted " + invalid); }
            catch (IllegalArgumentException expected) { }
        }
        var request = action(Kind.SETTINGS, B, B, GaugeAction.pack(new ValueSettings(1, 10)));
        var live = row.world();
        var session = new PanelSession(1, 1, row.contentVersion(), live, live.geometryVersion());
        var old = PanelCommit.bind(session, row, request);
        var wrongRow = PanelCommit.bind(session, row, request);
        assert old != null && wrongRow != null;
        assert PanelCommit.bind(session, row, action(Kind.CLEAR_PROMISES, B, B, 0)) == null;
        assert PanelCommit.bind(session, row, new GaugeAction(1, 2, row.contentVersion(), Kind.SETTINGS, B, B, 1, -1, "")) == null;
        assert wrongRow.submit(book, new LayoutBook.Layout(), ItemStack.EMPTY, bag, registries, null).equals("changed");
        assert wrongRow.submit(book, row, ItemStack.EMPTY, bag, registries, null).equals("changed");
        var blank = PanelCommit.bind(session, row, action(Kind.SETTINGS, EXTRA, EXTRA, 0));
        assert blank != null;
        var before = live.save(registries);
        assert blank.submit(book, row, ItemStack.EMPTY, bag, registries, null).equals("changed");
        assert !blank.permits(row, request, live, true) && row.world() == live && before.equals(live.save(registries));
        var buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), registries);
        try {
            GaugeAction.CODEC.encode(buf, request);
            var decoded = GaugeAction.CODEC.decode(buf);
            assert request.equals(decoded) && !buf.isReadable();
            check(decoded, ItemStack.EMPTY, ""); // one revision for both the unit and the number
        } finally { buf.release(); }
        assert FactoryLogistics.target(row.world().panelAt(B)) == 640;
        assert old.submit(book, row, ItemStack.EMPTY, bag, registries, null).equals("changed");
        assert row.contentVersion() == request.revision() + 1;
        System.out.println("PASS: one-shot panel commit: wrong row, stream, failed draft, retired world and live operation veto");
        check(request, ItemStack.EMPTY, "changed");
        var restored = new FactoryWorld(host, frequency, row.world().save(registries), registries);
        assert restored.panelAt(B).getValueSettings().equals(new ValueSettings(1, 10));
        restored.release();
        ok(Kind.SETTINGS, B, GaugeAction.pack(new ValueSettings(0, 32)));
        assert row.world().panelAt(B).upTo && FactoryLogistics.target(row.world().panelAt(B)) == 32;
    }

    private GaugeAction form(PanelForm.Operation op, FactoryPanelPosition from, List<Integer> grid) {
        var form = new PanelForm(op, 4, 12, List.of(new PanelForm.Input(from, 2)), grid, false, false);
        return new GaugeAction(1, 1, row.contentVersion(), Kind.CONFIGURE, B, from, 0, -1, "", form);
    }

    private void nativeForm() {
        var craft = List.of(0, -1, -1, 0, -1, -1, -1, -1, -1);
        var request = form(PanelForm.Operation.SAVE, A, craft);
        var buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), registries);
        try {
            GaugeAction.CODEC.encode(buf, request);
            var decoded = GaugeAction.CODEC.decode(buf);
            assert decoded.equals(request) && !buf.isReadable();
            check(decoded, ItemStack.EMPTY, "");
        } finally { buf.release(); }
        check(request, ItemStack.EMPTY, "changed");
        var restored = new FactoryWorld(host, frequency, row.world().save(registries), registries);
        try {
            var panel = restored.panelAt(B);
            assert panel.activeCraftingArrangement.size() == 9 && panel.activeCraftingArrangement.get(3).is(Items.OAK_PLANKS);
            assert panel.promiseClearingInterval == 12 && panel.recipeAddress.equals("装配站");
            assert new GaugeControls(FactorySnapshot.capture(restored, true)).gauge(B).expiration() == 12;
        } finally { restored.release(); }
        check(form(PanelForm.Operation.SAVE, EXTRA, craft), ItemStack.EMPTY, "gauge_wire");
        var keep = new PanelForm(PanelForm.Operation.SAVE, 4, 8, List.of(new PanelForm.Input(A, 2)), List.of(), false, true);
        check(new GaugeAction(1, 1, row.contentVersion(), Kind.CONFIGURE, B, B, 0, -1, "", keep), ItemStack.EMPTY, "");
        assert row.world().panelAt(B).activeCraftingArrangement.get(3).is(Items.OAK_PLANKS);
        var demand = new PanelForm(PanelForm.Operation.SAVE, 4, 12, List.of(new PanelForm.Input(A, 2)), craft, true, false);
        check(new GaugeAction(1, 1, row.contentVersion(), Kind.CONFIGURE, B, B, 0, -1, "", demand),
                ItemStack.EMPTY, "addon_improve"); // No loaded mixin: reject the entire form, not just the checkbox.
        check(form(PanelForm.Operation.SAVE, A, java.util.Collections.nCopies(9, 0)), ItemStack.EMPTY, "gauge_craft");
        check(form(PanelForm.Operation.SAVE, A, List.of()), ItemStack.EMPTY, "");
        check(form(PanelForm.Operation.DROP, A, List.of()), ItemStack.EMPTY, "");
        assert row.world().panelAt(B).targetedBy.isEmpty() && row.world().panelAt(A).targeting.isEmpty();
        wire(Kind.CONNECT, B, A, 2, "");
        System.out.println("PASS: virtual native form round trip, recipe, private address, stale rejection and disconnect");
    }

    private void check(GaugeAction edit, ItemStack sample, String error) {
        var old = row.world();
        long version = row.contentVersion(), revision = book.revision();
        int radio = Create.REDSTONE_LINK_NETWORK_HANDLER.globalPowerVersion.get();
        var before = old.save(registries);
        var inventory = bag.getStackInSlot(0).copy();
        var stack = sample.copy();
        String result = book.editGauge(row, edit, sample, bag, registries);
        assert result.equals(error) : edit + " expected '" + error + "' but got '" + result + "'";
        assert Create.REDSTONE_LINK_NETWORK_HANDLER.globalPowerVersion.get() == radio;
        assert !Create.LOGISTICS.logisticsNetworks.containsKey(frequency);
        assert ItemStack.matches(stack, sample) && row.world().frequency().equals(frequency);
        if (error.isEmpty()) {
            assert old.isClosed() && row.world() != old && row.world().published();
            assert version + 1 == row.contentVersion() && revision + 1 == book.revision();
            if (edit.kind() != Kind.ADD_SLOT && edit.kind() != Kind.REMOVE_SLOT)
                assert ItemStack.matches(inventory, bag.getStackInSlot(0));
        } else {
            assert row.world() == old && !old.isClosed() && before.equals(old.save(registries));
            assert version == row.contentVersion() && revision == book.revision();
            assert ItemStack.matches(inventory, bag.getStackInSlot(0));
        }
    }

    @SuppressWarnings("deprecation")
    private void edit(BlockState gauge, BlockState link) {
        var other = new LayoutBook.Layout();
        other.setStackInSlot(0, row.getStackInSlot(0).copy());
        book.keep(other);
        bag.setStackInSlot(0, new ItemStack(Items.COMPARATOR, 3));
        for (var entry : List.of(row, other)) assert book.editBlock(entry, A.pos(), gauge, bag, registries).isEmpty();
        assert book.editBlock(row, B.pos(), gauge, bag, registries).isEmpty();
        var peer = other.world();
        var untouched = peer.save(registries);
        assert bag.getStackInSlot(0).isEmpty();
        assert book.editBlock(row, A.pos(), gauge, bag, registries).equals("gauge_same");
        var add = action(Kind.ADD_SLOT, EXTRA, EXTRA, 0);
        check(add, ItemStack.EMPTY, "player_missing");
        bag.setStackInSlot(0, new ItemStack(Items.COMPARATOR));
        row.world().start(Level.OVERWORLD, BlockPos.ZERO);
        check(add, ItemStack.EMPTY, "changed");
        row.world().pause();
        check(add, ItemStack.EMPTY, "");
        check(add, ItemStack.EMPTY, "changed"); // stale revision
        check(action(Kind.ADD_SLOT, EXTRA, EXTRA, 0), ItemStack.EMPTY, "changed");
        assert bag.getStackInSlot(0).isEmpty() && row.world().boardAt(A.pos()).activePanels() == 2;

        var unsafe = new ItemStack(Items.STONE);
        var large = new CompoundTag();
        large.putString("payload", "x".repeat(4097));
        unsafe.set(DataComponents.CUSTOM_DATA, CustomData.of(large));
        check(sample(Kind.FILTER, A, 0), unsafe, "gauge_sample");
        check(sample(Kind.FILTER, A, 0), ItemStack.EMPTY, "empty_sample");
        var name = new ItemStack(Items.STONE);
        name.set(DataComponents.CUSTOM_NAME, Component.translatable("item.minecraft.stone"));
        var lot = new CompoundTag();
        lot.putInt("lot", 42);
        name.set(DataComponents.CUSTOM_DATA, CustomData.of(lot));
        check(sample(Kind.FILTER, A, 0), name, "");
        assert ItemStack.matches(name, row.world().panelAt(A).getFilter());
        ok(Kind.FILTER, A, 0);
        name.remove(DataComponents.CUSTOM_DATA);
        ((MappedRegistry<?>) BuiltInRegistries.ITEM).unfreeze();
        var filter = Registry.register(BuiltInRegistries.ITEM, "factory_controller:test_filter", FilterItem.regular(new Item.Properties()));
        var proxy = Registry.register(BuiltInRegistries.ITEM, "fluidlogistics:fluid_proxy/gauge_sample", new Item(new Item.Properties()));
        BuiltInRegistries.ITEM.freeze();
        check(sample(Kind.FILTER, A, 0), new ItemStack(filter), "gauge_sample");
        check(sample(Kind.FILTER, A, 0), new ItemStack(proxy), "gauge_sample");
        // Native picker / JEI samples have no hotbar index. Never interpret -1 as clearing a filter here.
        var pick = action(Kind.PICK_FILTER, A, A, 0);
        check(pick, unsafe, "gauge_sample");
        check(pick, new ItemStack(filter), "gauge_sample");
        check(pick, new ItemStack(proxy), "gauge_sample");
        check(pick, ItemStack.EMPTY, "empty_sample");
        check(pick, new ItemStack(Items.COPPER_INGOT, 32), "");
        assert ItemStack.matches(row.world().panelAt(A).getFilter(), new ItemStack(Items.COPPER_INGOT));
        assert peer.panelAt(A).getFilter().isEmpty();
        check(pick, new ItemStack(Items.STICK), "changed");
        check(action(Kind.PICK_FILTER, A, A, 0), new ItemStack(Items.STICK), "changed");
        ok(Kind.FILTER, A, 0);
        name.set(DataComponents.CUSTOM_NAME, Component.literal("batch"));
        name.setCount(16);
        check(sample(Kind.FILTER, A, 0), name, "");
        name.remove(DataComponents.CUSTOM_NAME);
        assert row.world().panelAt(A).getFilter().getCount() == 1 && row.world().panelAt(A).getFilter().has(DataComponents.CUSTOM_NAME);
        ok(Kind.FILTER, A, 0);
        assert row.world().panelAt(A).getFilter().isEmpty();
        check(sample(Kind.FILTER, A, 0), new ItemStack(Items.OAK_PLANKS), "");
        check(sample(Kind.FILTER, B, 0), new ItemStack(Items.STICK), "");
        ok(Kind.TARGET, B, 100);
        ok(Kind.UNIT, B, 0);
        assert FactoryLogistics.target(row.world().panelAt(B)) == 6400;
        ok(Kind.UNIT, B, 1);
        assert FactoryLogistics.target(row.world().panelAt(B)) == 100;
        slider();
        ok(Kind.TARGET, B, 0);
        ok(Kind.OUTPUT, B, 4);
        check(new GaugeAction(1, 1, row.contentVersion(), Kind.ADDRESS, B, B, 0, -1, "装配站"), ItemStack.EMPTY, "");
        var query = new AddressQuery(1,1,row.contentVersion(),B,java.util.UUID.randomUUID());
        assert query.read(row.world()).equals("装配站");
        var clear = query.change("装配站", "", new PanelForm(PanelForm.Operation.SAVE, 4, -1,
                java.util.List.of(), java.util.List.of(), false, false), null);
        check(clear, ItemStack.EMPTY, "");
        assert row.world().panelAt(B).recipeAddress.isEmpty();
        check(new GaugeAction(1, 1, row.contentVersion(), Kind.ADDRESS, B, B, 0, -1, "装配站"), ItemStack.EMPTY, "");
        check(clear, ItemStack.EMPTY, "changed");
        assert row.world().panelAt(B).recipeAddress.equals("装配站");
        wire(Kind.CONNECT, A, A, 1, "gauge_wire");
        wire(Kind.CONNECT, B, key(12), 1, "gauge_wire");
        wire(Kind.CONNECT, B, A, 1, "");
        nativeForm();
        row.world().panelAt(B).targetedBy.get(A).arrowBendMode = 3;
        row.world().panelAt(A).targeting.clear(); // an older save omitted the producer-side index
        wire(Kind.CONNECT, B, A, 2, "");
        assert row.world().panelAt(B).targetedBy.get(A).amount == 2 && row.world().panelAt(B).targetedBy.get(A).arrowBendMode == 3;
        assert row.world().panelAt(A).targeting.contains(B);
        var repaired = new FactoryWorld(host, frequency, row.world().save(registries), registries);
        assert repaired.panelAt(A).targeting.equals(java.util.Set.of(B));
        assert repaired.panelAt(B).targetedBy.get(A).amount == 2 && repaired.panelAt(B).targetedBy.get(A).arrowBendMode == 3;
        repaired.release();
        wire(Kind.CONNECT, EXTRA, A, 64, "");
        wire(Kind.DISCONNECT, EXTRA, A, 0, "");
        assert !row.world().panelAt(A).targeting.contains(EXTRA) && row.world().panelAt(EXTRA).targetedBy.isEmpty();

        bag.setStackInSlot(0, new ItemStack(link.getBlock()));
        assert book.editBlock(row, RADIO.pos(), link, bag, registries).isEmpty();
        assert row.world().getBlockState(RADIO.pos()).getValue(RedstoneLinkBlock.FACING) == FactoryPanelBlock.connectedDirection(gauge);
        wire(Kind.LINK, B, A, 0, "gauge_wire");
        wire(Kind.LINK, B, RADIO, 0, "");
        var dest = new FactoryPanelPosition(A.pos(), PanelSlot.TOP_RIGHT);
        wire(Kind.MOVE, B, EXTRA, 0, "slot_occupied");
        var move = action(Kind.MOVE, B, dest, 0);
        check(move, ItemStack.EMPTY, "");
        check(move, ItemStack.EMPTY, "changed");
        assert row.world().boardAt(B.pos()) == null;
        assert row.world().panelAt(dest).targetedBy.get(A).amount == 2;
        assert row.world().panelAt(A).targeting.contains(dest) && row.world().supportAt(RADIO.pos()).getLinkedPanels().contains(dest);
        assert row.world().panelAt(dest).recipeAddress.equals("装配站");
        var backing = B.pos().relative(FactoryPanelBlock.connectedDirection(gauge).getOpposite());
        wire(Kind.MOVE, dest, B, 0, "gauge_move");
        bag.setStackInSlot(0, new ItemStack(Items.STONE));
        assert book.editBlock(row, backing, Blocks.STONE.defaultBlockState(), bag, registries).isEmpty();
        wire(Kind.MOVE, dest, B, 0, "");
        assert row.world().panelAt(B).targetedBy.get(A).arrowBendMode == 3 && row.world().panelAt(dest) == null;
        assert book.editBlock(row, backing, Blocks.AIR.defaultBlockState(), bag, registries).isEmpty();
        bag.setStackInSlot(0, ItemStack.EMPTY);
        System.out.println("PASS: native moveTo, last slot, backing, stale click, radio and recipe wiring");
        wire(Kind.LINK, B, RADIO, 0, "gauge_wire");
        check(sample(Kind.CHANNEL, RADIO, 0), unsafe, "gauge_sample");
        var dyed = new ItemStack(Items.LEATHER_HELMET);
        dyed.set(DataComponents.DYED_COLOR, new DyedItemColor(0x123456, true));
        dyed.set(DataComponents.CUSTOM_NAME, Component.literal("private"));
        check(sample(Kind.CHANNEL, RADIO, 0), dyed, "");
        check(sample(Kind.CHANNEL, RADIO, 1), new ItemStack(Items.DIAMOND), "");
        ok(Kind.MODE, RADIO, 1);
        var first = row.world().channel(RADIO.pos(), 0);
        assert first.is(Items.LEATHER_HELMET) && !first.has(DataComponents.CUSTOM_NAME) && first.get(DataComponents.DYED_COLOR).rgb() == 0x123456;
        assert row.world().channel(RADIO.pos(), 1).is(Items.DIAMOND) && row.world().materials.contains(RADIO.pos());
        assert row.world().getBlockState(RADIO.pos()).getValue(RedstoneLinkBlock.RECEIVER);
        assert FactoryPanelBehaviour.linkAt(row.world().panelAt(B).getWorld(), RADIO).getLinkedPanels().contains(B);
        ok(Kind.CHANNEL, RADIO, 0);
        assert row.world().channel(RADIO.pos(), 0).isEmpty() && row.world().channel(RADIO.pos(), 1).is(Items.DIAMOND);
        ok(Kind.MODE, RADIO, 0);
        wire(Kind.UNLINK, B, RADIO, 0, "");
        assert row.world().panelAt(B).targetedByLinks.isEmpty();
        assert FactoryPanelBehaviour.linkAt(row.world().panelAt(B).getWorld(), RADIO).getLinkedPanels().isEmpty();

        var wood = new ItemStack(Items.OAK_PLANKS);
        row.world().panelAt(B).activeCraftingArrangement = List.of(wood, ItemStack.EMPTY, ItemStack.EMPTY, wood,
                ItemStack.EMPTY, ItemStack.EMPTY, ItemStack.EMPTY, ItemStack.EMPTY, ItemStack.EMPTY);
        wire(Kind.CONNECT, B, A, 3, "gauge_craft");
        wire(Kind.DISCONNECT, B, A, 0, "gauge_craft");
        check(sample(Kind.FILTER, A, 0), new ItemStack(Items.GOLD_INGOT), "gauge_craft");
        check(action(Kind.OUTPUT, B, B, 1), ItemStack.EMPTY, "gauge_craft");
        check(action(Kind.REMOVE_SLOT, A, A, 0), ItemStack.EMPTY, "gauge_craft");
        assert book.editBlock(row, A.pos(), Blocks.AIR.defaultBlockState(), bag, registries).equals("gauge_craft");
        ok(Kind.CLEAR_CRAFT, B, 0);
        var panel = row.world().panelAt(B);
        assert panel.activeCraftingArrangement.isEmpty() && panel.recipeOutput == 4 && panel.recipeAddress.equals("装配站");
        assert panel.targetedBy.get(A).amount == 2 && panel.getAmount() == 0;
        ok(Kind.ADDRESS, B, 0);
        assert row.world().panelAt(B).recipeAddress.isEmpty();
        wire(Kind.CONNECT, EXTRA, A, 1, "");
        wire(Kind.CONNECT, B, EXTRA, 1, "");
        wire(Kind.LINK, EXTRA, RADIO, 0, "");
        check(sample(Kind.FILTER, EXTRA, 0), new ItemStack(Items.APPLE), "");
        row.world().panelAt(EXTRA).targeting.clear(); // old one-sided records must not revive on re-add
        bag.setStackInSlot(0, new ItemStack(Items.APPLE, 64));
        check(action(Kind.REMOVE_SLOT, EXTRA, EXTRA, 0), ItemStack.EMPTY, "player_full");
        bag.setStackInSlot(0, ItemStack.EMPTY);
        ok(Kind.REMOVE_SLOT, EXTRA, 0);
        assert bag.getStackInSlot(0).is(Items.COMPARATOR) && bag.getStackInSlot(0).getCount() == 1;
        assert row.world().panelAt(EXTRA) == null && row.world().panelAt(A).targeting.equals(java.util.Set.of(B));
        assert row.world().boardAt(A.pos()).panels.get(EXTRA.slot()).getFilter().isEmpty();
        assert row.world().panelAt(B).targetedBy.size() == 1 && row.world().panelAt(B).targetedBy.get(A).amount == 2;
        assert FactoryPanelBehaviour.linkAt(row.world().panelAt(A).getWorld(), RADIO).getLinkedPanels().isEmpty();
        ok(Kind.REMOVE_SLOT, A, 0);
        assert row.world().boardAt(A.pos()) == null && row.world().panelAt(B).targetedBy.isEmpty();
        assert bag.getStackInSlot(0).getCount() == 2 && peer == other.world() && peer.save(registries).equals(untouched);
    }

    private void legacy(BlockState gauge) {
        var world = new FactoryWorld(host, frequency);
        assert world.setBlock(A.pos(), gauge) && world.enablePanel(A);
        assert world.setBlock(key(16).pos(), gauge) && world.enablePanel(key(16));
        var above = new FactoryPanelPosition(A.pos().relative(FactoryPanelBlock.connectedDirection(gauge)), A.slot());
        assert world.setBlock(above.pos(), gauge) && world.enablePanel(above);
        for (int i = 1; i <= 10; i++) assert world.setBlock(key(i).pos(), gauge) && world.enablePanel(key(i));
        var data = new CompoundTag();
        book.write(data, registries);
        data.getList("FactoryLayouts", Tag.TAG_COMPOUND).getCompound(0).put("World", world.save(registries));
        world.release();
        reload(data);
        wire(Kind.CONNECT, A, key(16), 1, "gauge_wire");
        wire(Kind.CONNECT, A, above, 1, "gauge_wire");
        for (int i = 1; i <= 9; i++) wire(Kind.CONNECT, A, key(i), 1, "");
        wire(Kind.CONNECT, A, key(10), 1, "gauge_inputs");
        wire(Kind.CONNECT, A, B, 64, ""); // editing the ninth need not allocate a tenth input
        assert row.world().materials.empty();
        bag.setStackInSlot(0, new ItemStack(Items.COMPARATOR));
        ok(Kind.ADD_SLOT, EXTRA, 0);
        assert bag.getStackInSlot(0).isEmpty();
        book.write(data, registries);
        reload(data);
        var paidDest = new FactoryPanelPosition(B.pos(), PanelSlot.BOTTOM_RIGHT);
        wire(Kind.MOVE, EXTRA, paidDest, 0, "");
        assert bag.getStackInSlot(0).isEmpty() && !row.world().materials.contains(A.pos());
        var moved = new CompoundTag();
        book.write(moved, registries);
        reload(moved);
        ok(Kind.REMOVE_SLOT, B, 0);
        assert bag.getStackInSlot(0).isEmpty() && row.world().materials.contains(B.pos());
        ok(Kind.REMOVE_SLOT, paidDest, 0);
        assert bag.getStackInSlot(0).is(Items.COMPARATOR) && bag.getStackInSlot(0).getCount() == 1;
        assert row.world().materials.empty();
        System.out.println("PASS: paid slot moved between legacy boards, reloaded and refunded exactly once");
        reload(data);
        bag.setStackInSlot(0, ItemStack.EMPTY);
        ok(Kind.REMOVE_SLOT, A, 0); // removing the unpaid slot must not consume the other slot's receipt
        assert bag.getStackInSlot(0).isEmpty() && row.world().materials.contains(A.pos());
        ok(Kind.REMOVE_SLOT, EXTRA, 0);
        assert bag.getStackInSlot(0).is(Items.COMPARATOR) && bag.getStackInSlot(0).getCount() == 1;
        reload(data);
        bag.setStackInSlot(0, ItemStack.EMPTY);
        ok(Kind.REMOVE_SLOT, EXTRA, 0);
        assert row.world().materials.empty() && row.world().panelAt(A).targetedBy.size() == 9;
        ok(Kind.REMOVE_SLOT, A, 0);
        assert bag.getStackInSlot(0).getCount() == 1 && row.world().materials.empty();
    }

    private void wall(BlockState gauge, BlockState link) {
        var wall = gauge.setValue(FactoryPanelBlock.FACE, AttachFace.WALL).setValue(FactoryPanelBlock.FACING, Direction.NORTH);
        var original = wall.setValue(FactoryPanelBlock.WATERLOGGED, true).setValue(FactoryPanelBlock.POWERED, true);
        var supplies = new ItemStackHandler(3);
        supplies.setStackInSlot(0, new ItemStack(Items.COMPARATOR, 4));
        supplies.setStackInSlot(1, new ItemStack(link.getBlock()));
        supplies.setStackInSlot(2, new ItemStack(Items.STONE));
        assert book.editBlock(row, A.pos(), original, supplies, registries).isEmpty();
        assert book.editBlock(row, B.pos(), gauge, supplies, registries).isEmpty();
        assert row.world().getBlockState(B.pos()) == wall;
        wire(Kind.CONNECT, B, A, 1, "");
        var behind = new FactoryPanelPosition(B.pos().south(), B.slot());
        assert book.editBlock(row, behind.pos(), wall, supplies, registries).isEmpty();
        wire(Kind.CONNECT, B, behind, 1, "gauge_wire");
        var third = key(3);
        assert book.editBlock(row, third.pos(), Blocks.STONE.defaultBlockState(), supplies, registries).isEmpty();
        assert book.editBlock(row, third.pos(), gauge, supplies, registries).isEmpty();
        assert row.world().getBlockState(third.pos()) == wall;
        wire(Kind.CONNECT, third, B, 1, "");
        assert book.editBlock(row, RADIO.pos(), link, supplies, registries).isEmpty();
        for (var endpoint : List.of(A, B, third)) wire(Kind.LINK, endpoint, RADIO, 0, "");
        int version = Create.REDSTONE_LINK_NETWORK_HANDLER.globalPowerVersion.get();
        // No radio tick or output pass: even unused transmitters must already have the exact reverse list.
        assert book.editBlock(row, B.pos(), Blocks.AIR.defaultBlockState(), supplies, registries).isEmpty();
        var panels = row.world().supportAt(RADIO.pos()).getLinkedPanels();
        assert panels.size() == 2 && panels.containsAll(List.of(A, third));
        assert book.editBlock(row, A.pos(), Blocks.STONE.defaultBlockState(), supplies, registries).isEmpty();
        assert row.world().supportAt(RADIO.pos()).getLinkedPanels().equals(List.of(third));
        assert book.editBlock(row, behind.pos(), Blocks.AIR.defaultBlockState(), supplies, registries).isEmpty();
        assert book.editBlock(row, third.pos(), Blocks.AIR.defaultBlockState(), supplies, registries).isEmpty();
        assert row.world().boards().isEmpty() && row.world().supportAt(RADIO.pos()).getLinkedPanels().isEmpty();
        assert Create.REDSTONE_LINK_NETWORK_HANDLER.globalPowerVersion.get() == version;
    }

    private void reload(CompoundTag data) {
        book.releaseWorlds();
        book = new LayoutBook(host, frequency, () -> {});
        book.append(data, registries, false);
        row = book.entries().getFirst();
    }
}
