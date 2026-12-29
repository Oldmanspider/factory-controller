package dev.factorycontroller;

import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBehaviour;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition;
import com.simibubi.create.foundation.gui.widget.IconButton;
import dev.factorycontroller.FactorySnapshot.Gauge;
import dev.factorycontroller.PanelPacket.Format;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

/** One addressed screen, one mirror and one server ticket. Never invoke the physical packet handler. */
final class PanelInteraction {
    private enum Button { SAVE, CONNECT, MOVE, RESET }
    private final GaugeDialog host;
    private final ClientFactoryLevel level;
    private final Gauge gauge;
    private final AddressQuery.Reply ticket;
    private final NativeForm draft;
    private final Format format;
    private Runnable send;
    private Button pressing;
    private int generation;
    private boolean retired;

    PanelInteraction(GaugeDialog host, ClientFactoryLevel level, Gauge gauge, boolean template, AddressQuery.Reply ticket) {
        if (gauge.device() != null && !gauge.device().type().path.equals("passive") || !gauge.key().equals(ticket.request().key()) || ticket.address() == null
                || level.behaviour(gauge.key()) == null) throw new IllegalArgumentException("Stale native target");
        this.host = host;
        this.level = level;
        this.gauge = gauge;
        this.ticket = ticket;
        format = template ? Format.TEMPLATE : gauge.fluid() != null ? Format.FLUID : Format.STOCK;
        draft = new NativeForm(gauge);
    }

    Screen open(int width, int height) {
        if (format != Format.STOCK)
            return AddonPage.open(this, level, gauge, ticket.address(), width, height).screen;
        return new VirtualPanelScreen(this, (FactoryPanelBehaviour) level.behaviour(gauge.key()), gauge, ticket.address(), width, height);
    }

    // A native init (including resize and recipe toggles) replaces all four widgets as a group.
    void bind(IconButton confirm, IconButton add, IconButton move, IconButton delete,
              IconButton craft, boolean active, Runnable nativeSend) {
        if (retired) return;
        draft.bind(craft, active);
        send = nativeSend;
        int current = ++generation;
        confirm.withCallback(() -> press(current, Button.SAVE));
        add.withCallback(() -> press(current, Button.CONNECT));
        move.withCallback(() -> press(current, Button.MOVE));
        delete.withCallback(() -> press(current, Button.RESET));
    }

    void close() { press(generation, Button.SAVE); }
    void discard() { retired = true; generation++; send = null; }
    boolean bound() { return send != null; }
    boolean matches(ClientFactoryLevel mirror, int menu, int view, long revision, FactoryPanelPosition target) {
        var request = ticket.request();
        return level == mirror && request.menu() == menu && request.view() == view && request.revision() == revision
                && request.key().equals(target);
    }
    private boolean submitting() { return pressing != null; }
    void flash(String key) { if (host.owns(this)) host.flash(key); }

    private void press(int current, Button button) {
        if (retired || send == null || current != generation || submitting() || !host.owns(this)) return;
        pressing = button;
        try { send.run(); }
        finally { pressing = null; } // Failure must not turn the next Escape into reset/move.
    }

    // Decode only packets produced by the expected screen. No looking up a slot in Minecraft.level.
    void capture(CustomPacketPayload packet, boolean demand, FactoryPanelBehaviour resourceDraft) {
        if (!host.owns(this)) return;
        try {
            var decoded = format.decode(packet, gauge.key());
            if (decoded.clear()) { host.clearPromises(this); return; }
            if (!GaugeControls.address(decoded.address())) { flash("length"); return; }
            if (decoded.fluid() != null && !submitting()) {
                // Expanding the FluidLogistics footer sends intermediate settings before init().
                AddonPage.updateDraft(resourceDraft, decoded);
                return;
            }
            var form = draft.collect(decoded, pressing == Button.RESET, demand, level);
            var request = ticket.request();
            var action = request.change(ticket.address(), decoded.address(), form, decoded.remove());
            host.accept(this, action == null ? null : new AddressQuery.Submit(request.nonce(), action),
                    pressing == Button.CONNECT || pressing == Button.MOVE, pressing == Button.MOVE);
        } catch (ReflectiveOperationException | RuntimeException failure) { flash("changed"); }
    }
}
