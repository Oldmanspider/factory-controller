package dev.factorycontroller;

import java.util.Objects;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition;
import com.simibubi.create.foundation.blockEntity.behaviour.filtering.FilteringBehaviour;
import dev.factorycontroller.FactorySnapshot.Gauge;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;

/** One child of a controller preview. A discarded screen must never run its physical removed() hook. */
final class EmbeddedPanel {
    private final ClientFactoryLevel mirror;
    private final FactoryPanelPosition key;
    private final FilteringBehaviour source;
    private PanelInteraction form;
    private Screen screen;
    private Runnable back, discard;
    private boolean retired;

    EmbeddedPanel(ClientFactoryLevel mirror, FactoryPanelPosition key) {
        this.mirror = Objects.requireNonNull(mirror);
        this.key = key;
        source = Objects.requireNonNull(mirror.behaviour(key));
        if (!live(mirror, key)) throw new IllegalStateException("Not a live virtual target");
    }

    boolean live(ClientFactoryLevel level, FactoryPanelPosition target) {
        return !retired && mirror == level && key.equals(target) && source.getWorld() == mirror
                && !source.blockEntity.isRemoved() && source.isActive() && mirror.behaviour(key) == source;
    }

    void open(GaugeDialog parent, Gauge gauge, boolean template, AddressQuery.Reply ticket,
              boolean shortClick, int width, int height) {
        if (!live(mirror, gauge.key()) || screen != null || form != null) throw new IllegalStateException();
        if (gauge.device() != null && !gauge.device().type().path.equals("passive")) {
            if (!PanelDevices.enabled() || template || gauge.device().type().path.equals("overflow") != (ticket != null))
                throw new AddonPanels.Unsupported("addon_extra");
            NativePanelPage.open(parent, this, (com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBehaviour) source,
                    gauge.device(), shortClick, width, height, ticket);
            return;
        }
        form = new PanelInteraction(parent, mirror, gauge, template, ticket);
        discard = form::discard;
        back = form::close;
        screen = Objects.requireNonNull(form.open(width, height));
    }

    void attach(Screen child, Runnable retire, int width, int height) {
        if (retired || form != null || screen != null) throw new IllegalStateException("Invalid child");
        screen = child;
        discard = retire;
        back = child::onClose;
        child.init(Minecraft.getInstance(), width, height);
    }

    Screen screen() { return screen; }
    boolean owns(PanelInteraction candidate) { return !retired && screen != null && form != null && form == candidate; }
    void back() { if (!retired && screen != null) back.run(); }
    void discard() {
        if (retired) return;
        retired = true;
        var cleanup = discard;
        screen = null;
        form = null;
        back = discard = null;
        if (cleanup != null) cleanup.run();
    }
}
