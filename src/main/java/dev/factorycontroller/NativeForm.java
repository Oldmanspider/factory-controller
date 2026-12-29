package dev.factorycontroller;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBehaviour;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelConnection;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition;
import com.simibubi.create.foundation.gui.widget.IconButton;
import dev.factorycontroller.FactorySnapshot.Gauge;
import dev.factorycontroller.PanelForm.Operation;
import net.minecraft.world.item.ItemStack;

/** Convert a native screen's draft to input references. Never infer deletion from a failed recipe search. */
final class NativeForm {
    private final Gauge gauge;
    private boolean bound, active, toggled;

    NativeForm(Gauge gauge) { this.gauge = gauge; }

    // The ordinary and resource screens both edit a detached behaviour, never the renderer's mirror.
    static void wire(FactoryPanelBehaviour draft, Gauge data) {
        if (!(draft.getWorld() instanceof ClientFactoryLevel level) || !draft.getPanelPosition().equals(data.key())
                || level.behaviour(data.key()) == draft || !draft.targetedBy.isEmpty() || !draft.targetedByLinks.isEmpty())
            throw new IllegalArgumentException("Expected a fresh preview draft");
        for (int i = 0; i < data.inputs().size(); i++) {
            var key = data.inputs().get(i);
            draft.targetedBy.put(key, new FactoryPanelConnection(key, data.inputAmounts().get(i)));
        }
        for (var pos : data.links()) draft.targetedByLinks.put(pos, new FactoryPanelConnection(GaugeControls.endpoint(pos), 1));
        draft.promiseClearingInterval = data.expiration();
    }

    // Both screens re-init on a recipe toggle and on resize. Only the former changes craftingActive.
    void bind(IconButton button, boolean crafting) {
        if (button != null && !gauge.pattern().isEmpty() && (gauge.extraWidth() != 0 || !PanelForm.largeEnabled())) button.active = false;
        if (bound && button != null && button.active && active != crafting) toggled = true;
        bound = true;
        active = crafting;
    }

    record Entry(FactoryPanelPosition key, int count, ItemStack icon) {}

    // Native packet maps do not preserve widget order. Serialize in snapshot order so grid indices
    // always refer to the same local inputs, and reject partial/foreign maps even on no-op saves.
    PanelForm collect(PanelPacket packet, boolean reset, boolean demand, ClientFactoryLevel level) {
        if (!gauge.key().equals(packet.target()) || packet.amounts().size() != gauge.inputs().size()
                || packet.remove() != null && !packet.amounts().containsKey(packet.remove()))
            throw new IllegalArgumentException("Stale native connections");
        var entries = new ArrayList<Entry>();
        for (var from : gauge.inputs()) {
            var amount = packet.amounts().get(from);
            if (amount == null) throw new IllegalArgumentException("Missing native input");
            entries.add(new Entry(from, amount, packet.craft().isEmpty() ? ItemStack.EMPTY : level.behaviour(from).getFilter()));
        }
        var op = reset ? Operation.RESET : packet.unlink() ? Operation.UNLINK_ALL
                : packet.remove() == null ? Operation.SAVE : Operation.DROP;
        return collect(op, packet.output(), packet.expiry(), demand, packet.fluid(), entries, packet.craft());
    }

    PanelForm collect(Operation op, int output, int expiry, boolean demand, FluidSettings fluid,
                      List<Entry> entries, List<ItemStack> cells) {
        boolean reset = op == Operation.RESET;
        boolean preserve = !reset && gauge.crafting() && !toggled;
        if (preserve && op == Operation.DROP || entries.size() != gauge.inputs().size()) throw new IllegalArgumentException();
        if (preserve || reset) output = gauge.output();
        var grid = new ArrayList<Integer>();
        int[] counts = new int[entries.size()];
        if (!preserve && !reset) for (var cell : cells) {
            int index = -1;
            if (!cell.isEmpty()) {
                for (int i = 0; i < entries.size(); i++)
                    if (ItemStack.isSameItemSameComponents(cell, entries.get(i).icon)) { index = i; break; }
                if (index < 0) throw new IllegalArgumentException();
                counts[index]++;
            }
            grid.add(index);
        }
        boolean changed = op != Operation.SAVE || demand != gauge.demand() || output != gauge.output()
                || expiry != gauge.expiration() || !Objects.equals(fluid, gauge.fluid())
                || !preserve && (gauge.crafting() || !grid.isEmpty());
        var inputs = new ArrayList<PanelForm.Input>();
        for (int i = 0; i < entries.size(); i++) {
            var entry = entries.get(i);
            if (!gauge.inputs().contains(entry.key)) throw new IllegalArgumentException();
            int old = GaugeControls.amount(gauge, entry.key);
            int amount = preserve || reset ? old : grid.isEmpty() ? entry.count : counts[i];
            inputs.add(new PanelForm.Input(entry.key, amount));
            changed |= amount != old;
        }
        return changed ? new PanelForm(op, output, expiry, inputs, grid, demand, preserve, fluid) : null;
    }
}
