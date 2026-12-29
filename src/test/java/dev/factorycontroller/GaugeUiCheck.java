package dev.factorycontroller;

import java.util.List;

import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock.PanelSlot;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition;
import dev.factorycontroller.FactorySnapshot.Gauge;
import dev.factorycontroller.GaugeAction.Kind;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.Items;

/** Same coordinate transform, snapshot index and command builder as the dialog. No client or GL. */
final class GaugeUiCheck {
    static void run(net.minecraft.world.level.block.state.BlockState board, net.minecraft.world.level.block.state.BlockState link) {
        var injected = new com.simibubi.create.foundation.gui.widget.IconButton(159, 67, (g, x, y) -> {});
        injected.setToolTip(net.minecraft.network.chat.Component.translatable("createimp.gui.factory_panel.demand_mode.title"));
        var original = List.copyOf(injected.getToolTip());
        injected.withCallback(() -> { throw new AssertionError("Would have sent a real-world packet"); });
        var clicks = new java.util.ArrayList<Boolean>();
        assert VirtualPanelScreen.bindDemand(injected, false, clicks::add);
        injected.onClick(160, 68);
        assert injected.green && clicks.equals(List.of(true));
        injected.onClick(160, 68);
        assert !injected.green && clicks.equals(List.of(true, false)) && injected.getToolTip().equals(original);
        assert VirtualPanelScreen.bindDemand(injected, true, next -> false);
        injected.onClick(160, 68);
        assert injected.green;
        System.out.println("PASS: actual Create IconButton keeps Improve tooltip, redirects toggle, rejects failed changes");
        for (int[] size : new int[][] { { 164, 118 }, { 320, 240 }, { 854, 480 } }) {
            var frame = GaugeControls.Frame.fit(size[0], size[1]);
            assert frame.x() >= 0 && frame.y() >= 0;
            assert frame.x() + GaugeControls.WIDTH * frame.scale() <= size[0];
            assert frame.y() + GaugeControls.HEIGHT * frame.scale() <= size[1];
        }
        assert GaugeControls.editable(7, 7, 7, false);
        assert !GaugeControls.editable(8, 7, 7, false) && !GaugeControls.editable(8, 8, 7, false);
        assert !GaugeControls.editable(8, 8, 8, true) && !GaugeControls.editable(-1, -1, -1, false);
        var target = new FactoryPanelPosition(BlockPos.ZERO, PanelSlot.TOP_RIGHT);
        var sameBoard = GaugeControls.endpoint(BlockPos.ZERO);
        var far = GaugeControls.endpoint(new BlockPos(11, 0, 0));
        var nearby = GaugeControls.endpoint(new BlockPos(1, 0, 0));
        var radio = GaugeControls.endpoint(new BlockPos(4, 0, 0));
        var click = new GaugeControls.Press(4, 7, 1, target, 8);
        assert !click.moved(6, 8) && click.moved(7, 10);
        var product = new Gauge(target, Items.STONE, 0, 0, 1, false, false, false, List.of(far, sameBoard),
                1, true, 1, List.of(19, 3), List.of(radio.pos()), false, 0, false, false, false);
        nativePacket(product, nearby);
        var view = new FactorySnapshot(0, false, List.of(), List.of(product, empty(far), empty(nearby), empty(sameBoard)), List.of());
        var controls = new GaugeControls(view);
        var replaced = new GaugeControls(new FactorySnapshot(0, false,
                List.of(new FactorySnapshot.Cell(target.pos(), link)), List.of(), List.of()));
        for (var action : List.of(Kind.CONNECT, Kind.DISCONNECT, Kind.LINK, Kind.UNLINK)) {
            assert !replaced.acknowledged(action, target, -1, 9) && !replaced.acknowledged(action, target, 9, 9);
            assert !controls.acknowledged(action, target, 8, 9) && controls.acknowledged(action, target, 9, 9);
        }
        var floor = board.setValue(com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock.FACE,
                net.minecraft.world.level.block.state.properties.AttachFace.FLOOR);
        var boundary = GaugeControls.endpoint(BlockPos.ZERO.east(16));
        var restocker = new Gauge(nearby, Items.STONE, 0, 0, 0, false, false, false, List.of(), 0, true, 1,
                List.of(), List.of(), false, 0, false, true, false);
        assert GaugeDialog.needsPicker(empty(nearby));
        assert !GaugeDialog.needsPicker(null) && !GaugeDialog.needsPicker(product);
        for (boolean crafting : List.of(false, true)) {
            var unavailable = new Gauge(nearby, Items.AIR, 0, 0, 0, false, false, false, List.of(), 0, true, 1,
                    List.of(), List.of(), crafting, 0, false, !crafting, false);
            assert !GaugeDialog.needsPicker(unavailable);
        }
        var wired = new GaugeControls(new FactorySnapshot(0, false, List.of(new FactorySnapshot.Cell(target.pos(), floor),
                new FactorySnapshot.Cell(nearby.pos(), floor), new FactorySnapshot.Cell(far.pos(), floor),
                new FactorySnapshot.Cell(boundary.pos(), floor)), List.of(product, restocker, empty(far), empty(boundary)), List.of()));
        assert wired.blocked(product, nearby, false).equals("restocker");
        assert wired.blocked(product, boundary, false).equals("range") && wired.blocked(product, far, false) == null;
        var nine = java.util.stream.IntStream.rangeClosed(1, 9).mapToObj(i -> GaugeControls.endpoint(BlockPos.ZERO.east(i))).toList();
        var full = new Gauge(target, Items.STONE, 0, 0, 1, false, false, false, nine, 1, true, 1,
                java.util.Collections.nCopies(9, 1), List.of(), false, 0, false, false, false);
        assert wired.blocked(full, far, false).equals("full_inputs");
        assert wired.blocked(product, far, false) == null;
        System.out.println("PASS: actor-only receipt, board-to-radio race, restocker, 16-block and nine-input limits");
        assert GaugeControls.connected(product, radio, true) && !GaugeControls.connected(product, nearby, false);
        assert GaugeControls.amount(product, sameBoard) == 3 && GaugeControls.amount(product, far) == 19;
        assert GaugeControls.amount(product, nearby) == 1;
        for (Kind kind : Kind.values()) {
            if (kind == Kind.CONFIGURE || kind == Kind.NATIVE) continue; // Structured messages, not scalar commands.
            int value = switch (kind) {
                case TARGET -> 100;
                case UNIT, MODE, CHANNEL -> 1;
                case OUTPUT, CONNECT -> 64;
                default -> 0;
            };
            var selected = kind == Kind.LINK || kind == Kind.UNLINK ? radio : sameBoard;
            int sample = kind == Kind.CHANNEL || kind == Kind.FILTER ? 8 : -1;
            var action = GaugeControls.command(14, 3, 8, kind, target, selected, value, sample, kind == Kind.ADDRESS ? "A" : "");
            assert action.menuId() == 14 && action.viewId() == 3 && action.revision() == 8 && action.hotbar() == sample;
            assert action.target().equals(kind == Kind.ADD_SLOT ? sameBoard : target);
            assert action.source().equals(switch (kind) {
                case ADD_SLOT, CONNECT, DISCONNECT, MOVE -> sameBoard;
                case LINK, UNLINK -> radio;
                default -> target;
            });
        }
        assert GaugeControls.address("") && GaugeControls.address("铜".repeat(25));
        assert !GaugeControls.address("x".repeat(26)) && !GaugeControls.address("\n") && !GaugeControls.address("\ud800");
        System.out.println("PASS: radio dialog scaling, virtual link selection, stale views and scalar action bindings");
    }

    private static void nativePacket(Gauge product, FactoryPanelPosition foreign) {
        var first = product.inputs().getFirst();
        var last = product.inputs().getLast();
        var amounts = new java.util.LinkedHashMap<FactoryPanelPosition, Integer>();
        amounts.put(last, 7);
        amounts.put(first, 19);
        var packet = new com.simibubi.create.content.logistics.factoryBoard.FactoryPanelConfigurationPacket(
                product.key(), "北站", amounts, List.of(), 4, 8, null, false, false, false);
        try {
            var decoded = PanelPacket.Format.STOCK.decode(packet, product.key());
            var draft = new NativeForm(product);
            var form = draft.collect(decoded, false, false, null);
            assert decoded.address().equals("北站") && form.expiration() == 8 && form.output() == 4;
            assert form.inputs().equals(List.of(new PanelForm.Input(first, 19), new PanelForm.Input(last, 7)));
            assert draft.collect(decoded, true, false, null).operation() == PanelForm.Operation.RESET;
            try { PanelPacket.Format.STOCK.decode(packet, foreign); throw new AssertionError("wrong slot"); }
            catch (IllegalArgumentException expected) { }
            try { PanelPacket.Format.FLUID.decode(packet, product.key()); throw new AssertionError("wrong screen"); }
            catch (IllegalArgumentException expected) { }
            for (var bad : List.of(java.util.Map.of(first, 19), java.util.Map.of(first, 19, foreign, 7))) {
                var invalid = new PanelPacket(product.key(), "", bad, List.of(), 1, 0, null, false, false, null);
                try { draft.collect(invalid, false, false, null); throw new AssertionError("stale connections"); }
                catch (IllegalArgumentException expected) { }
            }
            System.out.println("PASS: native Create packet, deterministic input order, wrong screen/target and incomplete maps rejected");
        } catch (ReflectiveOperationException e) { throw new AssertionError(e); }
    }

    private static Gauge empty(FactoryPanelPosition key) {
        return new Gauge(key, Items.AIR, 0, 0, 0, false, false, false, List.of(), 0, true, 1,
                List.of(), List.of(), false, 0, false, false, false);
    }
}
