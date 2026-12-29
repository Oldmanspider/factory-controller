package dev.factorycontroller;

import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBehaviour;
import com.simibubi.create.foundation.blockEntity.behaviour.ValueSettingsBehaviour.ValueSettings;
import com.simibubi.create.foundation.blockEntity.behaviour.ValueSettingsBoard;
import dev.factorycontroller.FactorySnapshot.Gauge;
import net.minecraft.world.item.Items;

/** Shared intent policy. Never call onShortInteract or the physical ValueSettingsPacket handler. */
final class PanelGesture {
    enum Tap { PICK_FILTER, REQUEST_FORM, LOCAL_DEVICE }
    static Tap tap(Gauge gauge) {
        if (gauge.device() != null && gauge.device().type().stock()) {
            if (!gauge.device().projection().selected()) return Tap.PICK_FILTER;
            if (!gauge.device().type().path.equals("filter")) return Tap.REQUEST_FORM;
        }
        if (gauge.device() != null) return Tap.LOCAL_DEVICE;
        return gauge.item() == Items.AIR && !gauge.restocker() && !gauge.crafting()
                ? Tap.PICK_FILTER : Tap.REQUEST_FORM;
    }

    static boolean hold(Gauge gauge) {
        return !gauge.restocker() && (gauge.device() == null ? gauge.item() != Items.AIR : gauge.device().type().scroll());
    }

    record Board(ValueSettingsBoard nativeBoard, ValueSettings initial) {}

    static boolean inside(ValueSettingsBoard board, ValueSettings value) {
        return board != null && board.milestoneInterval() > 0 && board.maxValue() > 0 && value != null
                && value.row() >= 0 && value.row() < board.rows().size()
                && value.value() >= 0 && value.value() <= board.maxValue();
    }

    // Both sides ask the installed behaviour. Resource units and step sizes belong to its display.
    static Board board(FactoryPanelBehaviour panel) {
        if (panel == null || !panel.isActive() || panel.panelBE().restocker) return null;
        if (PanelDevices.custom(panel)) {
            var type = NativeSlots.type(panel);
            if (!type.scroll()) return null;
            var board = panel.createBoard(null, null);
            var initial = type.extended() ? panel.getValueSettings() : scrollInitial(type, board, NativeSlots.capture(panel).mode());
            return inside(board, initial) ? new Board(board, initial) : null;
        }
        if (panel.getClass() != FactoryPanelBehaviour.class && !FluidGauges.extension(panel)
                || panel.getFilter().isEmpty() || !panel.acceptsValueSettings()
                || FluidGauges.fluid(panel) && !FluidGauges.proxy(panel.getFilter())) return null;
        var board = panel.createBoard(null, null);
        var initial = panel.getValueSettings();
        // Keep the existing bounded SETTINGS wire format. Never truncate a larger board.
        if (!inside(board, initial) || board.maxValue() > GaugeAction.BOARD_MAX
                || board.rows().size() > GaugeAction.BOARD_ROWS) return null;
        return new Board(board, initial);
    }

    static ValueSettings scrollInitial(NativeFrame.Type type, ValueSettingsBoard board, int value) {
        if (!type.scroll() || board == null || board.maxValue() != (type == NativeFrame.Type.COUNTER ? 256 : 5)
                || board.rows().size() != (type == NativeFrame.Type.COUNTER ? 4 : 1))
            throw new IllegalArgumentException("Unsupported scroll range");
        int row = Math.min(value / board.maxValue(), board.rows().size() - 1);
        return new ValueSettings(row, value - row * board.maxValue());
    }

    static boolean apply(FactoryWorld world, GaugeAction edit) {
        if (edit.kind() != GaugeAction.Kind.SETTINGS || !edit.target().equals(edit.source())
                || world.isClosed() || world.running() || world.published()) return false;
        var panel = PanelSession.local(world, edit.target());
        if (panel == null || PanelDevices.custom(panel)) return false;
        var spec = board(panel);
        var selection = edit.settings();
        if (spec == null || !inside(spec.nativeBoard(), selection)) return false;
        panel.setValueSettings(null, selection, false);
        return PanelSession.local(world, edit.target()) == panel && panel.getAmount() >= 0
                && (FluidGauges.fluid(panel) ? panel.getAmount() <= FluidSettings.MAX : selection.equals(panel.getValueSettings()));
    }
}
