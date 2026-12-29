package dev.factorycontroller;

import java.util.ArrayList;
import java.util.List;

import com.simibubi.create.content.logistics.BigItemStack;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBehaviour;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelConnection;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelScreen;
import com.simibubi.create.foundation.gui.widget.IconButton;
import dev.factorycontroller.FactorySnapshot.Gauge;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.world.item.ItemStack;

/** Embedded inside the controller: Create owns the entire form, the parent owns the menu and camera. */
public final class VirtualPanelScreen extends FactoryPanelScreen {
    private final PanelInteraction interaction;
    private List<GuiEventListener> allowed;
    private FactoryPanelBehaviour displayPanel;
    private boolean demand;

    static FactoryPanelBehaviour display(FactoryPanelBehaviour mirror, Gauge data, String address) {
        if (mirror == null || !(mirror.getWorld() instanceof ClientFactoryLevel) || !mirror.isActive()
                || !mirror.getPanelPosition().equals(data.key())) throw new IllegalArgumentException("Not a preview gauge");
        // Don't attach the editable connection map to the renderer or a ticking BE.
        var panel = new FactoryPanelBehaviour(mirror.panelBE(), data.key().slot()) {
            @Override public ItemStack getFilter() { return mirror.getFilter(); }
            @Override public int getPromised() { return data.promised(); }
            @Override public String getFrogAddress() { return null; }
        };
        panel.active = true;
        if (data.extraWidth() != 0 && ExtraGrid.available()) ExtraGrid.set(panel, data.extraWidth());
        panel.recipeAddress = address;
        panel.recipeOutput = data.output();
        panel.count = data.amount();
        panel.upTo = data.upTo();
        panel.activeCraftingArrangement = data.displayCraft();
        NativeForm.wire(panel, data);
        return panel;
    }

    public static BigItemStack input(FactoryPanelBehaviour panel, FactoryPanelConnection edge) {
        if (!(panel.getWorld() instanceof ClientFactoryLevel mirror)) throw new IllegalStateException("No preview");
        var source = FactoryPanelBehaviour.at(mirror, edge.from);
        if (source == null || !source.isActive()) throw new IllegalStateException("Missing preview input");
        return new BigItemStack(source.getFilter(), edge.amount);
    }

    VirtualPanelScreen(PanelInteraction interaction, FactoryPanelBehaviour mirror, Gauge gauge, String address, int width, int height) {
        super(display(mirror, gauge, address));
        this.interaction = interaction;
        demand = gauge.demand();
        init(Minecraft.getInstance(), width, height);
        if (!interaction.bound()) throw new IllegalStateException("Native screen bridge not installed");
    }

    @Override protected void init() {
        // Run after *all* tail injections, including Improve's independent physical packet button.
        // Create reinitializes on crafting changes too. Do not keep stale callbacks or allow keyboard focus.
        allowed = null;
        super.init();
        if (allowed == null) throw new IllegalStateException("Missing virtual button bindings");
        for (var widget : List.copyOf(children())) {
            if (allowed.contains(widget)) continue;
            if (widget instanceof IconButton button && bindDemand(button, demand, next -> {
                if (!ImproveDemand.set(displayPanel, next)) { interaction.flash("demand_unavailable"); return false; }
                demand = next;
                return true;
            })) {
                allowed.add(button);
            } else removeWidget(widget);
        }
        if (getFocused() != null && !allowed.contains(getFocused())) setFocused(null);
    }

    // Keep Improve's actual widget, icon, tooltip and tick logic. Only redirect its separate world packet.
    static boolean bindDemand(IconButton button, boolean initial, java.util.function.Predicate<Boolean> change) {
        if (button.getToolTip().isEmpty() || !(button.getToolTip().getFirst().getContents() instanceof TranslatableContents title)
                || !title.getKey().equals("createimp.gui.factory_panel.demand_mode.title")) return false;
        button.green = initial;
        button.withCallback(() -> {
            boolean next = !button.green;
            if (change.test(next)) button.green = next;
        });
        return true;
    }

    public void bind(IconButton confirm, IconButton delete, IconButton add, IconButton move, IconButton craft,
                     EditBox address, GuiEventListener expiration, FactoryPanelBehaviour displayPanel, boolean active, Runnable submit) {
        this.displayPanel = displayPanel;
        if (demand) ImproveDemand.set(displayPanel, true);
        allowed = new ArrayList<>(List.of(confirm, delete, add, move, address, expiration));
        if (craft != null) allowed.add(craft);
        if (!interaction.bound() && !displayPanel.recipeAddress.equals(address.getValue()))
            throw new IllegalStateException("Native address was not restored");
        interaction.bind(confirm, add, move, delete, craft, active, submit);
    }

    @Override public void removed() {} // Parent invalidation/teardown is never an implicit commit.
    @Override public void onClose() { interaction.close(); }

    public void capture(net.minecraft.network.protocol.common.custom.CustomPacketPayload packet) {
        interaction.capture(packet, demand, null);
    }
}
