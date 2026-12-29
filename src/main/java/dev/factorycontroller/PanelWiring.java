package dev.factorycontroller;

import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBehaviour;

/** Create owns creation of both indexes. Only the consumer's edge is authoritative on reload. */
final class PanelWiring {
    static String change(FactoryWorld world, FactoryPanelBehaviour to, GaugeAction action) {
        if (world.published() || world.running() || PanelSession.local(world, action.target()) != to) return "changed";
        if (!to.activeCraftingArrangement.isEmpty()) return "gauge_craft";
        var from = PanelSession.local(world, action.source());
        if (from == null || from == to) return "gauge_wire";
        boolean nativeSignal = !PanelDevices.order(to);
        if (nativeSignal ? !PanelDevices.custom(from) : !PanelDevices.ingredient(from)) return "gauge_wire";
        var edge = to.targetedBy.get(action.source());
        if (action.kind() == GaugeAction.Kind.DISCONNECT) {
            if (edge == null || !action.source().equals(edge.from)) return "gauge_wire";
            to.targetedBy.remove(action.source());
            from.targeting.remove(action.target());
        } else if (action.kind() == GaugeAction.Kind.CONNECT) {
            if (to.panelBE().restocker || from.panelBE().restocker || nativeSignal && action.value() != 1
                    || !GaugeEditor.compatible(world, to.getPos(), from.getPos(), false)) return "gauge_wire";
            int channel = nativeSignal ? NativeSignals.select(from, to) : 0;
            if (channel < 0) return "gauge_wire";
            if (edge != null && nativeSignal) return "";
            if (edge == null) {
                if (to.targetedBy.size() >= 9) return "gauge_inputs";
                if ((nativeSignal || PanelDevices.custom(from) || PanelDevices.custom(to)) && !NativeSignals.canAdd(world, from, to))
                    return "gauge_wire";
                to.addConnection(from.getPanelPosition());
                edge = to.targetedBy.get(action.source());
            }
            if (edge == null || !action.source().equals(edge.from)) return "gauge_wire";
            from.targeting.add(action.target()); // older layouts may lack the reverse index
            // Deployer already called onConnectionAdded inside addConnection. Preserve its variable index.
            if (!nativeSignal || !NativeSignals.indexed(to)) edge.amount = action.value();
            if (nativeSignal) {
                NativeSignals.bind(edge, channel);
            } else if (PanelDevices.custom(to) || PanelDevices.custom(from)) {
                NativeSignals.bind(edge, 3);
                if (!NativeSignals.safe(world, to)) return "gauge_wire";
            }
        } else return "changed";
        if (nativeSignal) to.checkForRedstoneInput();
        return "";
    }
}
