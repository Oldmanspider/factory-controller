package dev.factorycontroller;

import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBehaviour;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelSetItemMenu;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;

/** Owned by one native ghost menu. No global screen registry and no client classes on the server. */
public final class PickerSession {
    public interface Host { PickerSession factoryController$session(); }
    public interface Resource extends Host { void factoryController$attach(PickerSession session); }
    static final String MENU = "com.yision.fluidlogistics.content.logistics.factoryGauge.ResourceFactoryGaugeSetFilterMenu";
    static final String SCREEN = "com.yision.fluidlogistics.content.logistics.factoryGauge.client.ResourceFactoryGaugeSetFilterScreen";
    final FactoryPanelSetItemMenu menu;
    final FactoryPanelPosition fluid;
    final VirtualPanelPicker.Page page;
    VirtualPanelPicker.Background background;

    PickerSession(FactoryPanelSetItemMenu menu, VirtualPanelPicker.Page page, FactoryPanelPosition fluid) {
        this.menu = menu;
        this.page = page;
        this.fluid = fluid;
    }

    static PickerSession of(AbstractContainerMenu menu) {
        return menu instanceof Host host ? host.factoryController$session() : null;
    }

    static FactoryPanelSetItemMenu client(int id, Inventory inv, RegistryFriendlyByteBuf buf) {
        return buf.readBoolean() ? resource(id, inv, null, GaugeAction.readPanel(buf)) : new VirtualPanelPicker(id, inv, null);
    }

    static java.lang.reflect.Constructor<? extends FactoryPanelSetItemMenu> constructor() throws ReflectiveOperationException {
        return Class.forName(MENU, false, PickerSession.class.getClassLoader()).asSubclass(FactoryPanelSetItemMenu.class)
                .getConstructor(MenuType.class, int.class, Inventory.class, FactoryPanelBehaviour.class);
    }

    static void verify() throws ReflectiveOperationException {
        var type = constructor().getDeclaringClass();
        if (!Resource.class.isAssignableFrom(type)) throw new IllegalStateException("FluidPickerMixin missing on " + MENU);
        if (type.getDeclaredMethod("resolveResourceKey", Player.class, ItemStack.class).getReturnType() != ItemStack.class)
            throw new NoSuchMethodException(MENU + ".resolveResourceKey(Player, ItemStack):ItemStack");
        type.getDeclaredMethod("saveData", FactoryPanelBehaviour.class);
        var resolver = Class.forName("com.yision.fluidlogistics.api.factorygauge.FactoryGaugeFilterResolver");
        var gaugeType = Class.forName("com.yision.fluidlogistics.api.factorygauge.FactoryGaugeType");
        if (!resolver.isAssignableFrom(gaugeType.getMethod("filterResolver").getReturnType()))
            throw new NoSuchMethodException(gaugeType.getName() + ".filterResolver():FactoryGaugeFilterResolver");
        if (resolver.getMethod("resolve", Level.class, ItemStack.class).getReturnType() != java.util.Optional.class)
            throw new NoSuchMethodException(resolver.getName() + ".resolve(Level, ItemStack):Optional");
    }

    static FactoryPanelSetItemMenu resource(int id, Inventory inv, VirtualPanelPicker.Page page, FactoryPanelPosition key) {
        try {
            var panel = page == null ? null : page.world().panelAt(key);
            if (page != null && (panel == null || !FluidGauges.fluid(panel) || !(panel.getWorld() instanceof FactoryLevel)))
                throw FluidGauges.unsupported();
            // Never use the packet constructor: it looks up a block in the player's real level.
            var menu = constructor().newInstance(FactoryController.PANEL_PICKER.get(), id, inv, panel);
            ((Resource) menu).factoryController$attach(new PickerSession(menu, page, key));
            return menu;
        } catch (ReflectiveOperationException failure) { throw new IllegalStateException(MENU, failure); }
    }

    public Level level() {
        var panel = menu.contentHolder;
        if (panel == null || !panel.getPanelPosition().equals(fluid) || !FluidGauges.fluid(panel)
                || !(panel.getWorld() instanceof FactoryLevel) && !(panel.getWorld() instanceof ClientFactoryLevel))
            throw FluidGauges.unsupported();
        return panel.getWorld();
    }

    public void release() {
        var old = background;
        background = null;
        if (old != null) old.close();
    }

    public boolean valid(Player viewer) {
        return viewer == menu.player && (page == null ? viewer.level().isClientSide
                : viewer instanceof ServerPlayer server && server.isAlive() && !server.hasDisconnected()
                && page.parent().validPicker(server, page.request(), page.world(), page.geometry()));
    }

    ItemStack selection(int button) {
        return button == VirtualPanelPicker.CONFIRM ? menu.ghostInventory.getStackInSlot(0) : ItemStack.EMPTY;
    }

    public boolean finish(Player viewer, int button) {
        if (button != VirtualPanelPicker.CONFIRM && button != VirtualPanelPicker.CANCEL || page == null
                || !(viewer instanceof ServerPlayer server) || server.containerMenu != menu || !valid(server)) return false;
        var sample = selection(button);
        String error = sample.isEmpty() ? "" : page.parent().commitPicker(server, page, sample);
        if (server.containerMenu == menu && page.parent().stillValid(server))
            server.openMenu(page.parent().returnToPreview(menu.containerId, error));
        return true;
    }
}
