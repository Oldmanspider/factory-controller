package dev.factorycontroller;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock.PanelSlot;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlockEntity;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition;
import io.netty.buffer.Unpooled;
import net.liukrast.deployer.lib.logistics.board.AbstractPanelBehaviour;
import net.liukrast.deployer.lib.logistics.board.PanelType;
import net.liukrast.eg.content.logistics.board.led.*;
import net.liukrast.eg.content.logistics.board.pulse.*;
import net.liukrast.eg.networking.*;
import net.liukrast.eg.registry.EGPanels;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.world.level.block.state.BlockState;

/** Run with assertions enabled after NativeScreenFixture. No global registry or live Level. */
public final class NativePanelCheck {
    static final FactoryPanelPosition KEY = new FactoryPanelPosition(BlockPos.ZERO, PanelSlot.TOP_LEFT);
    static final FactoryPanelPosition LED = new FactoryPanelPosition(BlockPos.ZERO, PanelSlot.TOP_RIGHT);
    static final UUID FREQ = UUID.randomUUID();
    static RegistryAccess access;

    static AbstractPanelBehaviour mount(FactoryPanelBlockEntity board, FactoryPanelPosition key, PanelType<?> type) {
        var panel = type.create(board, key.slot());
        panel.active = true;
        panel.network = FREQ;
        board.panels.put(key.slot(), panel);
        board.attachBehaviourLate(panel);
        assert board.getBehaviour(panel.getType()) == panel;
        return panel;
    }

    private static NativePanelEdit wire(NativePanelEdit command) {
        var buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), access);
        try {
            command.write(buf);
            var decoded = NativePanelEdit.read(buf);
            assert !buf.isReadable();
            return decoded;
        } finally { buf.release(); }
    }

    private static void reject(Runnable attempt) {
        try { attempt.run(); throw new AssertionError("Invalid operation accepted"); }
        catch (IllegalArgumentException | IllegalStateException | io.netty.handler.codec.DecoderException | IndexOutOfBoundsException expected) { }
    }

    static List<net.minecraft.client.gui.components.EditBox> boxes(NativePanelPage page) {
        return page.screen.children().stream().filter(net.minecraft.client.gui.components.EditBox.class::isInstance)
                .map(net.minecraft.client.gui.components.EditBox.class::cast).toList();
    }

    static void call(NativePanelPage page, String method) throws Exception {
        var callback = page.screen.getClass().getSuperclass().getDeclaredMethod(method);
        callback.setAccessible(true);
        callback.invoke(page.screen);
    }

    public static void main(String[] args) throws Exception {
        if (!NativePanelCheck.class.desiredAssertionStatus()) throw new AssertionError("-ea required");
        var bootstrap = LayoutCheck.class.getDeclaredMethod("bootstrap");
        bootstrap.setAccessible(true);
        bootstrap.invoke(null);
        var registries = LayoutCheck.class.getDeclaredField("registries");
        registries.setAccessible(true);
        access = (RegistryAccess) registries.get(null);
        var create = FactoryWorldCheck.class.getDeclaredMethod("testBoard");
        create.setAccessible(true);
        var state = (BlockState) create.invoke(null);
        FactoryFeatureCheck.registerStates(state, net.minecraft.world.level.block.Blocks.DIRT.defaultBlockState());
        var host = new TestHost();
        var catalog = new PanelCatalog.Builder();
        NativeBindings.bind(catalog); // This stripped fixture has no FML registry event.
        PanelDevices.install(catalog, AbstractPanelBehaviour.class);
        NativeFlowCheck.run(host, state);
        var staged = new FactoryWorld(host, FREQ);
        var other = new FactoryWorld(host, FREQ);
        try (var client = new ClientFactoryLevel(new TestHost(true))) {
            for (var layout : List.of(staged, other)) {
                assert layout.setBlock(KEY.pos(), state) && layout.enablePanel(KEY) && layout.enablePanel(LED);
            }
            client.update(FactorySnapshot.devices(staged, false), access);
            var clientBoard = (FactoryPanelBlockEntity) client.getBlockEntity(KEY.pos());
            var pulse = (PulsePanelBehaviour) mount(staged.boardAt(KEY.pos()), KEY, EGPanels.PULSE.get());
            var lamp = (LedPanelBehaviour) mount(staged.boardAt(KEY.pos()), LED, EGPanels.LED.get());
            var remote = (PulsePanelBehaviour) mount(other.boardAt(KEY.pos()), KEY, EGPanels.PULSE.get());
            var mirror = (PulsePanelBehaviour) mount(clientBoard, KEY, EGPanels.PULSE.get());
            var lights = (LedPanelBehaviour) mount(clientBoard, LED, EGPanels.LED.get());
            assert NativePanelEdit.supported(pulse) && !pulse.isOn();
            System.out.println("PASS: Deployer PanelType.create on two private boards and a preview, same frequency and position");

            var events = new ArrayList<NativePanelPage.Result>();
            var page = new NativePanelPage(mirror, events::add);
            assert NativePanelPage.shortPress(mirror, false, net.minecraft.world.item.ItemStack.EMPTY).isEmpty();
            assert page.screen instanceof PulsePanelScreen && page.screen.behaviour != mirror;
            call(page, "init");
            var timing = boxes(page);
            assert timing.size() == 3;
            timing.getFirst().setValue("37");
            timing.getFirst().setValue("no");
            assert timing.getFirst().getValue().equals("37");
            timing.get(1).setValue("42");
            timing.get(2).setValue("8");
            assert page.screen.mouseClicked(75, 24, 0);
            assert page.screen.mouseScrolled(75, 24, 0, 1);
            assert page.screen.mouseClicked(75, 24, 1); // PULSE -> CLOCK -> PULSE -> LEVER
            page.screen.onConfirm();
            page.screen.removed();
            assert events.size() == 1 && events.getFirst().exit() == NativePanelPage.Exit.CONFIRM;
            var lever = wire(events.removeFirst().edit());
            assert pulse.getMode() == PulseMode.PULSE && mirror.getMode() == PulseMode.PULSE;
            lever.apply(staged, KEY, access);
            assert pulse.getMode() == PulseMode.LEVER && remote.getMode() == PulseMode.PULSE;
            assert pulse.getOnTicks() == 37 && pulse.getOffTicks() == 42 && pulse.getRepeats() == 8;
            System.out.println("PASS: Pulse original init, EditBox digit filter and non-default field preservation across mode switches");
            System.out.println("PASS: native PulsePanelScreen click/scroll/confirm -> original packet codec -> Deployer typed applySettings exactly once");
            var press = wire(NativePanelEdit.capture(new PulsePanelPressPacket(KEY), "", access));
            press.apply(staged, KEY, access);
            assert pulse.isOn() && !remote.isOn() && !mirror.isOn();
            press.apply(staged, KEY, access);
            assert !pulse.isOn();
            var button = wire(NativePanelEdit.capture(new PulsePanelUpdatePacket(KEY, PulseMode.BUTTON.ordinal(), 3, 6, 2), "定时器", access));
            button.apply(staged, KEY, access);
            assert pulse.getOnTicks() == 3 && pulse.getOffTicks() == 6 && pulse.getRepeats() == 2 && pulse.getCustomName().equals("定时器");
            press.apply(staged, KEY, access);
            assert pulse.isOn();
            System.out.println("PASS: native button/lever press, timings, repeats, Deployer rename; neighbour and client unchanged");

            var data = new CompoundTag();
            pulse.easyWriteSafe(data, access);
            mirror.easyRead(data, access, true);
            mirror.setCustomName(pulse.getCustomName());
            assert NativePanelPage.shortPress(mirror, true, net.minecraft.world.item.ItemStack.EMPTY).isEmpty();
            var fromPreview = NativePanelPage.shortPress(mirror, false, net.minecraft.world.item.ItemStack.EMPTY).orElseThrow();
            assert Arrays.equals(fromPreview.body(), press.body());
            for (int t = 1; t <= 3; t++) {
                staged.tick(); // TestHost is not a server; advance its private clock, then drive only the native behaviour.
                pulse.tick();
                assert pulse.isOn() == (t < 3);
            }
            wire(fromPreview).apply(staged, KEY, access);
            assert pulse.isOn() && !mirror.isOn() && !remote.isOn();
            System.out.println("PASS: pulse normal/Shift short interaction, three native ticks, falling edge and re-trigger");
            page = new NativePanelPage(mirror, events::add);
            var reopened = (PulsePanelBehaviour) page.screen.behaviour;
            assert reopened.getMode() == PulseMode.BUTTON && reopened.getOnTicks() == 3 && !reopened.isOn();
            assert reopened.getCustomName().equals("定时器");
            page.screen.mouseClicked(75, 24, 0);
            page.screen.onClose();
            assert events.size() == 1 && events.removeFirst().edit() == null && mirror.getMode() == PulseMode.BUTTON;
            System.out.println("PASS: safe config round-trip and reopen; Back discards unconfirmed mode, no runtime output copied");

            var initial = new LedPanelUpdatePacket(LED, LedMode.ON_OFF.ordinal(), 0x22dd88, 0x121212, new int[]{0xbb00ff, 0x1166aa});
            wire(NativePanelEdit.capture(initial, "灯", access)).apply(staged, LED, access);
            var tag = new CompoundTag();
            lamp.easyWriteSafe(tag, access);
            lights.easyRead(tag, access, true);
            lights.setCustomName(lamp.getCustomName());
            var colorPage = new NativePanelPage(lights, events::add);
            assert colorPage.screen instanceof LedPanelScreen;
            call(colorPage, "init");
            boxes(colorPage).getFirst().setValue("#ABCDEF");
            assert colorPage.screen.mouseScrolled(75, 24, 0, -1);
            // EG 2.5.0 cycleMode -> init stores the previous boxes twice, once under the new mode.
            // Check the actual screen before any controller serialization; don't normalize this away.
            var visible = boxes(colorPage).stream().map(box -> box.getValue().replace("#", ""))
                    .map(value -> Integer.parseInt(value, 16)).toList();
            assert visible.equals(List.of(0xabcdef, 0x121212)) : visible;
            assert Arrays.equals(lights.getStates(), new int[]{0xbb00ff, 0x1166aa});
            boxes(colorPage).get(0).setValue("#CC3344");
            boxes(colorPage).get(1).setValue("#AA2200");
            call(colorPage, "lambda$init$1");
            colorPage.screen.tick();
            assert boxes(colorPage).size() == 3;
            boxes(colorPage).getLast().setValue("#665544");
            call(colorPage, "lambda$init$1");
            colorPage.screen.tick();
            assert boxes(colorPage).size() == 4;
            call(colorPage, "lambda$init$2");
            colorPage.screen.tick();
            assert boxes(colorPage).size() == 3;
            colorPage.screen.onConfirm();
            var ledEdit = wire(events.removeFirst().edit());
            ledEdit.apply(staged, LED, access);
            assert lamp.getMode() == LedMode.STATES && lights.getMode() == LedMode.ON_OFF;
            assert lamp.getOnColor() == 0xabcdef && lamp.getOffColor() == 0x121212;
            assert Arrays.equals(lamp.getStates(), new int[]{0xcc3344, 0xaa2200, 0x665544}) : Arrays.toString(lamp.getStates());
            System.out.println("PASS: native LED edit boxes, state addition/removal, tick rebuild, colour parsing and state order");
            var renamed = new NativePanelPage(lights, events::add);
            var nameField = net.liukrast.deployer.lib.logistics.board.screen.BasicPanelScreen.class.getDeclaredField("nameBox");
            nameField.setAccessible(true);
            var field = new net.minecraft.client.gui.components.EditBox(null, 100, 12, net.minecraft.network.chat.Component.empty());
            nameField.set(renamed.screen, field);
            field.setValue("  指示灯  ");
            renamed.screen.onClose();
            var change = wire(events.removeFirst().edit());
            assert change.action() == NativePanelEdit.Action.NAME;
            change.apply(staged, LED, access);
            assert lamp.getCustomName().equals("指示灯") && lamp.getMode() == LedMode.STATES && lights.getCustomName().equals("灯");
            System.out.println("PASS: close with changed name applies only the stripped name, without replacing current LED settings");
            for (int i = 0; i < 4; i++) {
                var nav = new NativePanelPage(mirror, events::add);
                var callback = net.liukrast.deployer.lib.logistics.board.screen.BasicPanelScreen.class.getDeclaredMethod("lambda$init$" + i);
                callback.setAccessible(true);
                callback.invoke(nav.screen);
                nav.screen.removed();
                assert events.size() == 1 && events.removeFirst().exit() == NativePanelPage.Exit.values()[i + 2];
            }
            var cancelled = new NativePanelPage(lights, events::add);
            cancelled.discard();
            cancelled.screen.removed();
            assert events.isEmpty();
            System.out.println("PASS: reset, new connection, inputs and move exit to parent exactly once; explicit discard silent");
            var aux = new FactoryPanelPosition(KEY.pos(), PanelSlot.BOTTOM_LEFT);
            for (var item : List.of(EGPanels.COUNTER, EGPanels.LOGIC, EGPanels.INT, EGPanels.NIXIE, EGPanels.CORNER)) {
                var type = (PanelType<?>) item.get();
                var server = mount(staged.boardAt(KEY.pos()), aux, type);
                var preview = mount(clientBoard, aux, type);
                var basic = new NativePanelPage(preview, events::add);
                assert basic.screen.behaviour != preview;
                var box = new net.minecraft.client.gui.components.EditBox(null, 100, 12, net.minecraft.network.chat.Component.empty());
                nameField.set(basic.screen, box);
                box.setValue("  原生表  ");
                var values = basic.valueBoard();
                basic.screen.onConfirm();
                var rename = events.removeFirst();
                assert rename.exit() == NativePanelPage.Exit.CONFIRM && rename.edit().action() == NativePanelEdit.Action.NAME;
                wire(rename.edit()).apply(staged, aux, access);
                assert server.getCustomName().equals("原生表") && preview.getCustomName().isEmpty();
                reject(() -> press.apply(staged, aux, access));
                if (item == EGPanels.COUNTER) {
                    assert values.rows().size() == 4 && values.maxValue() == 256;
                    var edit = NativePanelEdit.counter(new com.simibubi.create.foundation.blockEntity.behaviour.ValueSettingsBehaviour.ValueSettings(2, 19));
                    wire(edit).apply(staged, aux, access);
                    assert server.getValueSettings().value() == 531;
                    reject(() -> NativePanelEdit.counter(new com.simibubi.create.foundation.blockEntity.behaviour.ValueSettingsBehaviour.ValueSettings(4, 1)).apply(staged, aux, access));
                } else if (item == EGPanels.LOGIC || item == EGPanels.INT) {
                    assert values.rows().size() == 1 && values.maxValue() > 0;
                } else assert values == null;
                System.out.println("PASS: " + type.asClass().getSimpleName() + " native base page + rename, board max=" + (values == null ? "n/a" : values.maxValue()));
            }
            reject(() -> ledEdit.apply(staged, KEY, access));
            reject(() -> press.apply(staged, LED, access));
            reject(() -> new NativePanelPage(pulse, events::add));
            var foreign = new FactoryPanelPosition(KEY.pos().above(), KEY.slot());
            reject(() -> NativePanelEdit.capture(new PulsePanelPressPacket(foreign), "", access).apply(staged, KEY, access));
            reject(() -> new NativePanelEdit(lever.action(), "", new byte[97]));
            reject(() -> new NativePanelEdit(lever.action(), "", new byte[]{1}).apply(staged, KEY, access));
            reject(() -> new NativePanelEdit(lever.action(), "", Arrays.copyOf(lever.body(), lever.body().length + 1)).apply(staged, KEY, access));
            reject(() -> new NativePanelEdit(NativePanelEdit.Action.NAME, "name\n", new byte[0]));
            other.publish();
            reject(() -> press.apply(other, KEY, access));
            assert !remote.isOn() && remote.getCustomName().isEmpty() && pulse.getMode() == PulseMode.BUTTON;
            System.out.println("PASS: foreign position, wrong kind, non-preview, malformed/trailing bytes, oversized and published-world vetoes");
        } finally {
            staged.release();
            other.release();
            net.minecraft.Util.shutdownExecutors();
        }
    }
}
