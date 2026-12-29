package dev.factorycontroller;

import static dev.factorycontroller.NativePanelCheck.*;
import java.util.ArrayList;
import dev.factorycontroller.GaugeAction.Kind;
import dev.factorycontroller.FactorySnapshot.Update;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock.PanelSlot;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition;
import com.simibubi.create.foundation.blockEntity.behaviour.ValueSettingsBehaviour.ValueSettings;
import net.minecraft.world.item.Items;
import io.netty.buffer.Unpooled;
import net.liukrast.eg.content.logistics.board.led.LedPanelBehaviour;
import net.liukrast.eg.content.logistics.board.pulse.*;
import net.liukrast.eg.networking.*;
import net.minecraft.nbt.*;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.items.ItemStackHandler;

final class NativeFlowCheck {
    private final LayoutBook book;
    private final LayoutBook.Layout row;
    private final ItemStackHandler empty = new ItemStackHandler(0);
    private NativeFlowCheck(TestHost host, CompoundTag seed) {
        book = new LayoutBook(host, FREQ, () -> {});
        var tag = new CompoundTag();
        var layouts = new ListTag();
        for (String name : java.util.List.of("A", "B")) {
            var entry = new CompoundTag();
            entry.putString("Name", name);
            entry.put("World", seed.copy());
            layouts.add(entry);
        }
        tag.put("FactoryLayouts", layouts);
        book.append(tag, access, false);
        row = book.entries().getFirst();
    }
    static void run(TestHost host, BlockState state) {
        var seed = new FactoryWorld(host, FREQ);
        try {
            assert seed.setBlock(KEY.pos(), state);
            var pulseItem = new ItemStack(net.minecraft.world.item.Items.LEVER);
            var ledItem = new ItemStack(net.minecraft.world.item.Items.REDSTONE_LAMP);
            assert PanelDevices.add(seed, seed.boardAt(KEY.pos()), KEY.slot(), pulseItem);
            assert PanelDevices.add(seed, seed.boardAt(KEY.pos()), LED.slot(), ledItem);
            assert !PanelDevices.add(seed, seed.boardAt(KEY.pos()), KEY.slot(), ledItem);
            var saved = seed.save(access);
            for (var type : java.util.List.of(NativeFrame.Type.COUNTER, NativeFrame.Type.LOGIC)) {
                var key = new FactoryPanelPosition(KEY.pos(), PanelSlot.BOTTOM_LEFT);
                var copy = seed.copyForEdit(access);
                try {
                    var item = type == NativeFrame.Type.COUNTER ? Items.CLOCK : Items.COMPARATOR;
                    assert PanelDevices.add(copy, copy.boardAt(key.pos()), key.slot(), new ItemStack(item));
                    var chain = new NativeFlowCheck(host, copy.save(access));
                    try { chain.chain(key, type); }
                    finally { chain.book.releaseWorlds(); }
                } finally { copy.release(); }
            }
            crossBoard(host, state, seed, pulseItem, ledItem);
            var flow = new NativeFlowCheck(host, saved);
            try { flow.check(host); }
            finally { flow.book.releaseWorlds(); }
        } finally { seed.release(); }
    }
    static final class Projections {
    static void check(net.minecraft.core.RegistryAccess access) {
        var raw = new CompoundTag();
        raw.putUUID("Freq", java.util.UUID.randomUUID());
        raw.putString("Address", "private");
        raw.putString("RecipeAddress", "private");
        var stack = new CompoundTag();
        stack.putString("id", "minecraft:gold_ingot");
        stack.putInt("count", 51);
        stack.put("components", new CompoundTag());
        raw.put("Filter", stack);
        raw.putInt("Stock", 4);
        for (var path : PanelProjection.paths()) {
            var type = NativeFrame.Type.valueOf("extra_gauges:" + path);
            var p = PanelProjection.from(type, raw);
            var fields = p.fields();
            assert !fields.contains("Freq") && !fields.contains("Address") && !fields.contains("RecipeAddress");
            if (type.stock()) {
                assert p.icon() == Items.GOLD_INGOT && fields.getCompound("Filter").getInt("count") == 1;
                assert !fields.getCompound("Filter").contains("components");
            } else assert !fields.contains("Filter");
            var buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), access);
            try {
                var frame = new NativeFrame(type, "", p.mode(), 0, 0, 0, java.util.List.of(), 0, p);
                frame.write(buf);
                assert NativeFrame.read(buf).equals(frame) && !buf.isReadable();
            } finally { buf.release(); }
        }
        var type = NativeFrame.Type.valueOf("extra_gauges:overflow");
        var view = PanelProjection.from(type, raw);
        raw.putInt("Stock", 5);
        assert view.sameConfiguration(PanelProjection.from(type, raw)) && !view.equals(PanelProjection.from(type, raw));
        raw.putFloat("Start", 10);
        assert !view.sameConfiguration(PanelProjection.from(type, raw));
        raw.putFloat("Start", Float.NaN);
        try { PanelProjection.from(type, raw); throw new AssertionError("NaN"); }
        catch (IllegalArgumentException expected) { }
        raw.putIntArray("PairPos", new int[4]);
        try { PanelProjection.from(NativeFrame.Type.valueOf("extra_gauges:corner"), raw); throw new AssertionError("invalid pair"); }
        catch (IllegalArgumentException expected) { }
        raw.putString("Expression", "x".repeat(1025));
        try { PanelProjection.from(NativeFrame.Type.valueOf("extra_gauges:expression"), raw); throw new AssertionError("unbounded text"); }
        catch (IllegalArgumentException expected) { }
        System.out.println("PASS: ten native projections, redacted network/address/components, bounded fields, immutable configuration");
    }
    }
    private static void crossBoard(TestHost host, BlockState state, FactoryWorld foreign, ItemStack pulse, ItemStack led) {
        var world = new FactoryWorld(host, FREQ);
        var lampKey = new com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition(KEY.pos().east(15), LED.slot());
        var farKey = new com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition(KEY.pos().east(16), LED.slot());
        try {
            // Consumer first: save order cannot be used as the source index.
            for (var key : java.util.List.of(lampKey, farKey, KEY)) {
                assert world.setBlock(key.pos(), state);
                assert PanelDevices.add(world, world.boardAt(key.pos()), key.slot(), key.equals(KEY) ? pulse : led);
            }
            for (var key : java.util.List.of(lampKey, farKey)) {
                var select = new GaugeAction(7, 2, 0, Kind.CONNECT, key, KEY, 1, -1, "");
                assert GaugeEditor.apply(world, select, ItemStack.EMPTY, access).isEmpty() == key.equals(lampKey);
            }
            var button = NativePanelEdit.capture(new PulsePanelUpdatePacket(KEY, PulseMode.BUTTON.ordinal(), 3, 4, 2), "", access);
            button.apply(world, KEY, access);
            NativePanelEdit.capture(new PulsePanelPressPacket(KEY), "", access).apply(world, KEY, access);
            world.tick();
            ((PulsePanelBehaviour)world.panelAt(KEY)).tick();
            var copy = world.copyForEdit(access);
            try {
                var source = (PulsePanelBehaviour)copy.panelAt(KEY);
                var lamp = (LedPanelBehaviour)copy.panelAt(lampKey);
                var edge = lamp.targetedBy.get(KEY);
                edge.cachedSource = new java.lang.ref.WeakReference<>(foreign.panelAt(KEY));
                FactoryLogistics.checkConnections((FactoryLevel)lamp.getWorld(), lamp.panelBE());
                assert edge.cachedSource.get() == null;
                assert source.targeting.contains(lampKey) && lamp.getColor() == lamp.getOnColor();
                for (int i = 2; i <= 3; i++) {
                    copy.tick(); source.tick();
                    assert source.isOn() == (i < 3);
                    assert lamp.getColor() == (i < 3 ? lamp.getOnColor() : lamp.getOffColor());
                }
                assert ((PulsePanelBehaviour)world.panelAt(KEY)).isOn() && !((PulsePanelBehaviour)foreign.panelAt(KEY)).isOn();
            } finally { copy.release(); }
            System.out.println("PASS: 15-block cross-board signal, 16 rejected, foreign cache cleared, timer survives mid-pulse reload and native LED falls on tick 3");
        } finally { world.release(); }
    }

    private GaugeAction intent(NativeIntent data) {
        return new GaugeAction(7, 2, row.contentVersion(), Kind.NATIVE, KEY, KEY, 0, -1, "", null, data);
    }
    private GaugeAction signal(Kind kind, int value) {
        return new GaugeAction(7, 2, row.contentVersion(), kind, LED, KEY, value, -1, "");
    }
    private void edit(GaugeAction action, boolean success) {
        var before = row.world();
        var saved = before.save(access);
        long revision = row.contentVersion();
        var buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), access);
        try {
            GaugeAction.CODEC.encode(buf, action);
            var decoded = GaugeAction.CODEC.decode(buf);
            assert decoded.equals(action) && !buf.isReadable();
            var error = book.editGauge(row, decoded, ItemStack.EMPTY, empty, access);
            assert error.isEmpty() == success : error;
            if (success) assert row.world() != before && before.isClosed() && row.contentVersion() == revision + 1;
            else assert row.world() == before && !before.isClosed() && saved.equals(before.save(access)) && row.contentVersion() == revision;
        } finally { buf.release(); }
    }
    private FactorySnapshot frame(FactorySnapshot base) {
        var data = base == null ? FactorySnapshot.devices(row.world(), false) : SnapshotDelta.between(base, FactorySnapshot.status(row.world(), base));
        var buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), access);
        try {
            Update.CODEC.encode(buf, new Update(7, 2, base == null, data));
            var result = Update.CODEC.decode(buf).merge(base);
            assert result != null && !buf.isReadable();
            return result;
        } finally { buf.release(); }
    }
    private LedPanelBehaviour lamp() { return (LedPanelBehaviour) row.world().panelAt(LED); }
    private void scroll(FactoryPanelPosition key, NativeFrame.Type type, int band, int value, boolean ok) {
        var data = NativePanelEdit.scroll(type, new ValueSettings(band, value)).intent(type, access);
        edit(new GaugeAction(7, 2, row.contentVersion(), Kind.NATIVE, key, key, 0, -1, "", null, data), ok);
    }
    private void edge(FactoryPanelPosition from, FactoryPanelPosition to, boolean ok) {
        edit(new GaugeAction(7, 2, row.contentVersion(), Kind.CONNECT, to, from, 1, -1, ""), ok);
    }
    private void chain(FactoryPanelPosition key, NativeFrame.Type type) {
        boolean counter = type == NativeFrame.Type.COUNTER;
        var untouched = book.world(1).save(access);
        var press = NativePanelEdit.capture(new PulsePanelPressPacket(KEY), "", access).intent(NativeFrame.Type.PULSE, access);
        edit(intent(NativePanelEdit.capture(new PulsePanelUpdatePacket(KEY, PulseMode.LEVER.ordinal(), 7, 9, 3), "", access)
                .intent(NativeFrame.Type.PULSE, access)), true);
        scroll(key, type, counter ? 4 : 1, 0, false);
        scroll(key, type, 0, counter ? 257 : 6, false);
        scroll(key, type, counter ? 3 : 0, counter ? 256 : 5, true);
        try (var client = new ClientFactoryLevel(new TestHost(true))) {
            var max = frame(null);
            client.update(max, access);
            var mirror = (com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBehaviour)client.behaviour(key);
            var nativeFrame = NativeSlots.capture(mirror);
            assert nativeFrame.mode() == (counter ? 1024 : 5);
            assert PanelGesture.scrollInitial(type, mirror.createBoard(null, null), nativeFrame.mode())
                    .equals(new ValueSettings(counter ? 3 : 0, counter ? 256 : 5));
            scroll(key, type, 0, counter ? 2 : 0, true);
            edge(KEY, key, true);
            edge(key, LED, true);
            edge(LED, key, false);
            edge(key, KEY, false);
            var initial = frame(null);
            client.update(initial, access);
            NativeRenderCheck.dark(client, initial);
            var skin = client.skin(initial.gauges().stream().filter(g -> g.key().equals(key)).findFirst().orElseThrow());
            edit(intent(press), true);
            assert NativeSlots.output(row.world().panelAt(key)) == 1;
            assert lamp().getColor() == (counter ? lamp().getOffColor() : lamp().getOnColor());
            var update = frame(initial);
            client.update(update, access);
            var gauge = update.gauges().stream().filter(g -> g.key().equals(key)).findFirst().orElseThrow();
            assert gauge.device().output() == 1 && skin.equals(client.skin(gauge));
            assert NativeSlots.capture(com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBehaviour.at(client, key)).equals(gauge.device());
            edit(intent(press), true);
            assert NativeSlots.output(row.world().panelAt(key)) == (counter ? 1 : 0);
            edit(intent(press), true);
            assert NativeSlots.output(row.world().panelAt(key)) == (counter ? 2 : 1);
            assert lamp().getColor() == lamp().getOnColor();
            var high = frame(null);
            client.update(high, access);
            NativeRenderCheck.run(client, high, key);
            scroll(key, type, 0, 3, true); // higher threshold or NOR of one high input
            assert lamp().getColor() == lamp().getOffColor();
            assert untouched.equals(book.world(1).save(access));
            System.out.println("PASS: " + type + " registered factory, scroll endpoint, invalid rows, isolated two-stage native chain, delta, reload and reconfiguration");
        }
    }
    private void check(TestHost host) {
        var other = book.world(1);
        var original = other.save(access);
        var first = row.world();
        long version = row.contentVersion();
        var session = new PanelSession(7, 2, version, first, first.geometryVersion());
        assert session.current(row, 7, 2, version) && !session.current(row, 8, 2, version) && !session.current(row, 7, 1, version);
        assert !session.current(book.entries().get(1), 7, 2, version);
        assert !new PanelSession(7, 2, version, first, first.geometryVersion()+1).current(row, 7, 2, version);
        var pulseType = NativeFrame.Type.PULSE;
        var press = NativePanelEdit.capture(new PulsePanelPressPacket(KEY), "", access).intent(pulseType, access);
        edit(intent(press), false);
        var change = NativePanelEdit.capture(new PulsePanelUpdatePacket(KEY, PulseMode.LEVER.ordinal(), 7, 9, 3), "开关", access);
        var action = intent(change.intent(pulseType, access));
        assert PanelDevices.accepts(first, action);
        var probe = first.copyForEdit(access);
        try {
            assert PanelDevices.accepts(probe, action) : probe.save(access);
            var status = GaugeEditor.apply(probe, action, ItemStack.EMPTY, access);
            assert status.isEmpty() : status;
        } finally { probe.release(); }
        edit(action, true);
        edit(action, false);
        assert !session.current(row, 7, 2, version);
        assert ((PulsePanelBehaviour)row.world().panelAt(KEY)).getCustomName().equals("开关");
        System.out.println("PASS: native intent via GaugeAction and LayoutBook; menu/view/geometry/world/replay isolation");
        edit(intent(change.intent(NativeFrame.Type.LED, access)), false);
        edit(intent(new NativeIntent(pulseType, new byte[]{127})), false);
        edit(intent(NativePanelEdit.capture(new PulsePanelPressPacket(LED), "", access).intent(pulseType, access)), false);
        edit(intent(new NativeIntent(pulseType, java.util.Arrays.copyOf(press.bytes(), press.bytes().length+1))), false);
        edit(new GaugeAction(7, 2, row.contentVersion(), Kind.TARGET, KEY, KEY, 5, -1, ""), false);
        edit(signal(Kind.CONNECT, 2), false);
        edit(new GaugeAction(7, 2, row.contentVersion(), Kind.CONNECT, KEY, LED, 1, -1, ""), false);
        System.out.println("PASS: malformed/trailing, wrong position/device, scalar overwrite, noninteractive press, reverse and quantity veto; original NBT identical");
        edit(signal(Kind.CONNECT, 1), true);
        edit(new GaugeAction(7, 2, row.contentVersion(), Kind.REMOVE_SLOT, KEY, KEY, 0, -1, ""), false);
        assert lamp().targetedBy.containsKey(KEY) && row.world().panelAt(KEY).targeting.contains(LED);
        assert lamp().getColor() == lamp().getOffColor();
        try (var client = new ClientFactoryLevel(new TestHost(true))) {
            var base = frame(null);
            client.update(base, access);
            var mirror = (PulsePanelBehaviour) client.behaviour(KEY);
            var controls = new GaugeControls(base);
            assert !GaugeDialog.needsPicker(controls.gauge(LED)) && controls.blocked(controls.gauge(LED), KEY, false) == null;
            assert controls.blocked(controls.gauge(KEY), LED, false) != null;
            assert mirror.getMode() == PulseMode.LEVER && mirror.getCustomName().equals("开关") && !mirror.isOn();
            assert ((LedPanelBehaviour)client.behaviour(LED)).targetedBy.isEmpty();
            var events = new ArrayList<NativePanelPage.Result>();
            var ledPage = new NativePanelPage((LedPanelBehaviour)client.behaviour(LED), events::add);
            try { NativePanelCheck.call(ledPage, "init"); } catch (Exception failure) { throw new AssertionError(failure); }
            boxes(ledPage).getFirst().setValue("#1267ED");
            ledPage.screen.onConfirm();
            ledPage.screen.removed();
            assert events.size() == 1;
            var ledIntent = events.removeFirst().edit().intent(NativeFrame.Type.LED, access);
            edit(new GaugeAction(7, 2, row.contentVersion(), Kind.NATIVE, LED, LED, 0, -1, "", null, ledIntent), true);
            assert lamp().getOnColor() == 0x1267ed && ((LedPanelBehaviour)client.behaviour(LED)).getOnColor() != 0x1267ed;
            client.update(frame(null), access);
            assert ((LedPanelBehaviour)client.behaviour(LED)).getOnColor() == 0x1267ed;
            mirror = (PulsePanelBehaviour)client.behaviour(KEY);
            System.out.println("PASS: LED EditBox -> real confirm -> intent -> transaction -> refreshed preview, no picker or reverse signal");
            var page = new NativePanelPage(mirror, events::add);
            page.exit(NativePanelPage.Exit.BACK, "新开关");
            edit(intent(events.getFirst().edit().intent(pulseType, access)), true);
            assert ((PulsePanelBehaviour)row.world().panelAt(KEY)).getCustomName().equals("新开关");
            base = frame(null);
            client.update(base, access);
            var updated = (PulsePanelBehaviour)client.behaviour(KEY);
            var beforeLight = client.skin(new GaugeControls(base).gauge(LED));
            edit(intent(NativePanelPage.shortPress(updated, false, ItemStack.EMPTY).orElseThrow().intent(pulseType, access)), true);
            assert lamp().getColor() == lamp().getOnColor() && !updated.isOn();
            System.out.println("PASS: original Create addConnection + Deployer REDSTONE mode and supplier + native Pulse press drives LED after copy/reindex");
            var delta = frame(base);
            client.update(delta, access);
            assert beforeLight.equals(client.skin(new GaugeControls(delta).gauge(LED))); // static VBO is reusable
            assert new GaugeControls(base).gauge(LED).device().output() != new GaugeControls(delta).gauge(LED).device().output();
            assert ((PulsePanelBehaviour)client.behaviour(KEY)).isOn();
            assert ((LedPanelBehaviour)client.behaviour(LED)).getColor() == lamp().getOnColor();
            System.out.println("PASS: full projection -> client mirror -> native Back rename and short press -> delta mirror without server graph");
        }
        var saved = row.world().save(access);
        for (String field : java.util.List.of("Type", "OnTicks", "Extra", "SignalInputs")) {
            var corrupt = saved.copy();
            var slots = corrupt.getList("Blocks", Tag.TAG_COMPOUND).getCompound(0).getCompound("Board").getCompound("ControllerNativeV1");
            var pulse = slots.getCompound(KEY.slot().getSerializedName());
            switch (field) {
                case "Type" -> pulse.putString(field, "FILTER");
                case "SignalInputs" -> slots.getCompound(LED.slot().getSerializedName()).getList(field, Tag.TAG_COMPOUND)
                        .getCompound(0).putString("deployer$id", "deployer:stock_connection");
                default -> pulse.putInt(field, 999999);
            }
            try {
                var invalid = new FactoryWorld(host, FREQ, corrupt, access);
                invalid.release();
                throw new AssertionError("Accepted " + field);
            } catch (IllegalArgumentException expected) { }
        }
        assert row.world().save(access).equals(saved);
        System.out.println("PASS: unknown device, clamped value, unexpected data and stock-as-redstone rejected on restore");
        var reopened = new FactoryWorld(host, FREQ, saved, access);
        try {
            assert saved.equals(reopened.save(access));
            NativePanelEdit.capture(new PulsePanelPressPacket(KEY), "", access).apply(reopened, KEY, access);
            assert ((LedPanelBehaviour)reopened.panelAt(LED)).getColor() == lamp().getOffColor();
            assert lamp().getColor() == lamp().getOnColor();
        } finally { reopened.release(); }
        edit(signal(Kind.DISCONNECT, 0), true);
        assert lamp().getColor() == lamp().getOffColor() && row.world().panelAt(KEY).targeting.isEmpty();
        assert original.equals(other.save(access));
        System.out.println("PASS: disk round-trip, native falling edge, disconnect refresh, no cross-layout effects at identical coordinates/frequency");
        edit(new GaugeAction(7, 2, row.contentVersion(), Kind.REMOVE_SLOT, KEY, KEY, 0, -1, ""), true);
        assert row.world().panelAt(KEY) == null && lamp().isActive();
        paid(host);
        edit(new GaugeAction(7, 2, row.contentVersion(), Kind.REMOVE_SLOT, LED, LED, 0, -1, ""), true);
        assert row.world().boardAt(LED.pos()) == null && empty.getSlots() == 0;
        System.out.println("PASS: device item identity, occupied slot rejection, connected removal veto, no refund on unpaid detachment and last-slot cleanup");
    }

    private void paid(TestHost host) {
        var inventory = new ItemStackHandler(1);
        var payment = new ItemStack(net.minecraft.world.item.Items.LEVER);
        inventory.setStackInSlot(0, payment.copy());
        var buy = new GaugeAction(7, 2, row.contentVersion(), Kind.ADD_SLOT, KEY, KEY, 0, -1, "");
        try {
            // build() resolves a real player's selected inventory slot before this shared transaction.
            var add = LayoutBook.class.getDeclaredMethod("editGauge", LayoutBook.Layout.class, GaugeAction.class,
                    ItemStack.class, ItemStack.class, net.neoforged.neoforge.items.IItemHandler.class, net.minecraft.core.HolderLookup.Provider.class);
            add.setAccessible(true);
            var error = (String)add.invoke(book, row, buy, ItemStack.EMPTY, payment, inventory, access);
            assert error.isEmpty() : error;
        } catch (ReflectiveOperationException error) { throw new AssertionError(error); }
        assert inventory.getStackInSlot(0).isEmpty();
        var save = row.world().save(access);
        var reload = new FactoryWorld(host, FREQ, save, access);
        try { assert reload.save(access).equals(save); } finally { reload.release(); }
        var remove = new GaugeAction(7, 2, row.contentVersion(), Kind.REMOVE_SLOT, KEY, KEY, 0, -1, "");
        edit(remove, false); // no destination for the refund, after staging and removing the real behaviour
        assert book.editGauge(row, remove, ItemStack.EMPTY, inventory, access).isEmpty();
        assert ItemStack.matches(inventory.getStackInSlot(0), payment) && row.world().panelAt(KEY) == null;
        edit(remove, false);
        System.out.println("PASS: mixed paid/unpaid slots, exact debit, receipt reload, failed refund rolls back, retry refunds once");
    }
}
