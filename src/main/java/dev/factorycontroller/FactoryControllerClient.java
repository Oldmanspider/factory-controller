package dev.factorycontroller;

import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelSetItemScreen;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelSetItemMenu;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Inventory;
import com.simibubi.create.foundation.gui.AllGuiTextures;
import com.simibubi.create.foundation.gui.widget.IconButton;
import net.minecraft.client.Minecraft;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.RegisterMenuScreensEvent;
import net.neoforged.neoforge.client.event.ScreenEvent;
import net.neoforged.neoforge.common.NeoForge;

@EventBusSubscriber(modid = FactoryController.MOD_ID, value = Dist.CLIENT)
public final class FactoryControllerClient {
    private FactoryControllerClient() { }

    static final net.minecraft.client.resources.model.ModelResourceLocation TEMPLATE_BODY =
            net.minecraft.client.resources.model.ModelResourceLocation.standalone(
                    net.minecraft.resources.ResourceLocation.parse("createimp:block/template_panel/panel"));

    @SubscribeEvent
    public static void registerPanelBody(net.neoforged.neoforge.client.event.ModelEvent.RegisterAdditional event) {
        if (AddonCompatibility.IMPROVE.installed()) event.register(TEMPLATE_BODY);
    }

    @SubscribeEvent
    public static void registerScreens(RegisterMenuScreensEvent event) {
        event.register(FactoryController.MENU.get(), FactoryControllerScreen::new);
        // Preserve the exact class registered by Create's JEI ghost ingredient handler.
        event.register(FactoryController.PANEL_PICKER.get(), FactoryControllerClient::pickerScreen);
        AddonCompatibility.FLUID.check("ResourceFactoryGaugeSetFilterScreen / ResourceFactoryGaugeScreen", () -> {
            var loader = FactoryControllerClient.class.getClassLoader();
            var type = Class.forName(PickerSession.SCREEN, false, loader).asSubclass(AbstractContainerScreen.class);
            type.getConstructor(PickerSession.constructor().getDeclaringClass(), Inventory.class, Component.class);
            fluidConfirm(type);
            AddonPage.verify(true);
        });
        AddonCompatibility.IMPROVE.check("TemplatePanelScreen", () -> AddonPage.verify(false));
        NeoForge.EVENT_BUS.addListener(FactoryControllerClient::initPicker);
        NeoForge.EVENT_BUS.addListener(FactoryControllerClient::pickerKey);
        NeoForge.EVENT_BUS.addListener(FactoryControllerClient::renderPicker);
        NeoForge.EVENT_BUS.addListener(FactoryControllerClient::closePicker);
    }

    @SuppressWarnings("unchecked")
    static AbstractContainerScreen<FactoryPanelSetItemMenu> pickerScreen(FactoryPanelSetItemMenu menu, Inventory inv, Component title) {
        if (menu instanceof VirtualPanelPicker) return new FactoryPanelSetItemScreen(menu, inv, title);
        try {
            var session = PickerSession.of(menu);
            if (session == null || session.fluid == null) throw FluidGauges.unsupported();
            return (AbstractContainerScreen<FactoryPanelSetItemMenu>) Class.forName(PickerSession.SCREEN)
                    .getConstructor(menu.getClass(), Inventory.class, Component.class).newInstance(menu, inv, title);
        } catch (ReflectiveOperationException error) { throw new IllegalStateException(PickerSession.SCREEN, error); }
    }

    private static java.lang.reflect.Field fluidConfirm(Class<?> type) throws ReflectiveOperationException {
        var field = type.getDeclaredField("confirmButton");
        if (!IconButton.class.isAssignableFrom(field.getType()) || !field.trySetAccessible())
            throw new IllegalAccessException(type.getName() + ".confirmButton:IconButton");
        return field;
    }

    static void bindFluidConfirm(AbstractContainerScreen<?> screen, FactoryPanelSetItemMenu picker) {
        try {
            var button = (IconButton) fluidConfirm(screen.getClass()).get(screen);
            button.withCallback(() -> finishPicker(picker, VirtualPanelPicker.CONFIRM));
        } catch (ReflectiveOperationException error) { throw new IllegalStateException(PickerSession.SCREEN + ".confirmButton", error); }
    }

    private static void initPicker(ScreenEvent.Init.Post event) {
        if (!(event.getScreen() instanceof AbstractContainerScreen<?> screen)
                || !(screen.getMenu() instanceof FactoryPanelSetItemMenu picker) || PickerSession.of(picker) == null) return;
        if (PickerSession.of(picker).fluid != null) {
            bindFluidConfirm(screen, picker);
            return;
        }
        // Create 6.0.10 has one confirm widget. Ignore unrelated mod overlay buttons.
        var texture = AllGuiTextures.FACTORY_GAUGE_SET_ITEM;
        for (var widget : event.getListenersList()) {
            if (widget instanceof IconButton button && button.getX() == screen.getGuiLeft() + texture.getWidth() - 40
                    && button.getY() == screen.getGuiTop() + texture.getHeight() - 25) {
                button.withCallback(() -> finishPicker(picker, VirtualPanelPicker.CONFIRM));
                return;
            }
        }
    }

    private static void pickerKey(ScreenEvent.KeyPressed.Pre event) {
        if (!(event.getScreen() instanceof AbstractContainerScreen<?> screen)
                || !(screen.getMenu() instanceof FactoryPanelSetItemMenu picker) || PickerSession.of(picker) == null) return;
        if (event.getKeyCode() == org.lwjgl.glfw.GLFW.GLFW_KEY_ESCAPE
                || Minecraft.getInstance().options.keyInventory.matches(event.getKeyCode(), event.getScanCode())) {
            event.setCanceled(true);
            finishPicker(picker, VirtualPanelPicker.CANCEL);
        }
    }

    private static void finishPicker(FactoryPanelSetItemMenu picker, int action) {
        var mc = Minecraft.getInstance();
        if (mc != null && mc.player != null && mc.player.containerMenu == picker && mc.gameMode != null)
            mc.gameMode.handleInventoryButtonClick(picker.containerId, action);
    }

    record PickerView(FactoryPreview canvas, FactorySnapshot snapshot, String originalName, String draft)
            implements VirtualPanelPicker.Background {
        @Override public void close() { canvas.close(); }
    }

    private static void renderPicker(ScreenEvent.Render.Pre event) {
        if (event.getScreen() instanceof AbstractContainerScreen<?> screen) {
            var session = PickerSession.of(screen.getMenu());
            if (session == null || !(session.background instanceof PickerView view)) return;
            var g = event.getGuiGraphics();
            g.pose().pushPose();
            try {
                // Put preview labels and item icons behind Create's unmodified GUI and its slots.
                g.pose().translate(0, 0, -175);
                view.canvas().render(g, screen.width, screen.height, -1, -1, view.snapshot());
                g.flush();
            } finally { g.pose().popPose(); }
        }
    }

    private static void closePicker(ScreenEvent.Closing event) {
        // AbstractContainerScreen.removed() skips menu.removed() if the player is already gone.
        if (event.getScreen() instanceof AbstractContainerScreen<?> screen) {
            var session = PickerSession.of(screen.getMenu());
            if (session != null) session.release();
        }
    }
}
