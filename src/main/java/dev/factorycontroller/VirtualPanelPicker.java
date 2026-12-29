package dev.factorycontroller;

import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBehaviour;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelSetItemMenu;
import net.minecraft.network.chat.Component;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.world.MenuProvider;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;

/** Create's native item picker. FluidLogistics has its own menu with the same session contract. */
final class VirtualPanelPicker extends FactoryPanelSetItemMenu implements PickerSession.Host {
    static final int CONFIRM = 1, CANCEL = 2;
    record Page(FactoryControllerMenu parent, GaugeAction request, FactoryWorld world, long geometry,
                Component title) implements MenuProvider {
        @Override public Component getDisplayName() { return title; }
        @Override public boolean shouldTriggerClientSideContainerClosingOnOpen() { return false; }
        @Override public FactoryPanelSetItemMenu createMenu(int id, Inventory inv, Player player) {
            var panel = world.panelAt(request.target());
            if (panel != null && FluidGauges.fluid(panel)) return PickerSession.resource(id, inv, this, request.target());
            return new VirtualPanelPicker(id, inv, this);
        }
        @Override public void writeClientSideData(AbstractContainerMenu menu, RegistryFriendlyByteBuf buf) {
            var key = PickerSession.of(menu).fluid;
            buf.writeBoolean(key != null);
            if (key != null) buf.writeBlockPos(key.pos()).writeEnum(key.slot());
        }
    }

    // Per-menu lifetime; no client classes or global view registry on the dedicated server.
    interface Background { void close(); }
    private final PickerSession session;
    @Override public PickerSession factoryController$session() { return session; }

    @Override public void removed(Player player) {
        try { super.removed(player); }
        finally { session.release(); }
    }

    VirtualPanelPicker(int id, Inventory inv, Page page) {
        // Skip Create's buffer constructor: it resolves the target in Minecraft.level. GhostItemMenu
        // creates its own inventory independently.
        super(FactoryController.PANEL_PICKER.get(), id, inv, (FactoryPanelBehaviour) null);
        session = new PickerSession(this, page, null);
    }

    @Override public boolean stillValid(Player viewer) {
        return session.valid(viewer);
    }

    @Override public boolean clickMenuButton(Player viewer, int button) {
        return session.finish(viewer, button);
    }

    // MenuBase calls this from removed(), including on disconnect and during openMenu itself.
    @Override protected void saveData(FactoryPanelBehaviour unused) {}
}
