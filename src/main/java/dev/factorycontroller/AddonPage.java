package dev.factorycontroller;

import static dev.factorycontroller.PanelPacket.read;

import java.util.List;
import java.util.Objects;

import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBehaviour;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlockEntity;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock.PanelSlot;
import com.simibubi.create.foundation.blockEntity.behaviour.filtering.FilteringBehaviour;
import com.simibubi.create.foundation.gui.widget.IconButton;
import dev.factorycontroller.FactorySnapshot.Gauge;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.world.level.Level;

/** Embed the actual optional screen. Its own sendIt builds the native form; only the final transport changes. */
public final class AddonPage {
    public interface Host { void factoryController$attach(AddonPage page); }
    private final PanelInteraction interaction;
    private final Gauge gauge;
    private final FilteringBehaviour detached;
    final Screen screen;
    private final java.lang.reflect.Method send;

    // Both constructors resolve input icons before init. Never consult Minecraft.level for a local slot.
    public static Level world(Object screen, Level original) {
        try {
            var panel = (FilteringBehaviour) read(screen, "behaviour");
            return panel.getWorld() instanceof ClientFactoryLevel mirror ? mirror : original;
        } catch (ReflectiveOperationException error) { throw new IllegalStateException(error); }
    }

    static AddonPage open(PanelInteraction interaction, ClientFactoryLevel level, Gauge gauge, String address, int width, int height) {
        try { return new AddonPage(interaction, level, gauge, address, width, height); }
        catch (ReflectiveOperationException error) { throw new IllegalStateException("Unsupported gauge screen", error); }
    }

    private static Class<?> screenType(boolean fluid) throws ClassNotFoundException {
        String name = fluid ? "com.yision.fluidlogistics.content.logistics.factoryGauge.client.ResourceFactoryGaugeScreen"
                : "com.molox.createimp.screen.TemplatePanelScreen";
        return Class.forName(name, false, AddonPage.class.getClassLoader());
    }

    static void verify(boolean fluid) throws ReflectiveOperationException {
        var type = screenType(fluid);
        if (!Host.class.isAssignableFrom(type)) throw new IllegalStateException("Missing virtual screen hooks on " + type);
        type.getConstructor(type.getDeclaredField("behaviour").getType());
        for (String field : List.of("behaviour", "addressBox", "confirmButton", "newInputButton", "deleteButton", "relocateButton"))
            type.getDeclaredField(field);
        if (fluid) type.getDeclaredMethod("sendIt");
        else {
            type.getDeclaredMethod("sendIt", TemplateEdit.Fields.POS, boolean.class);
            type.getDeclaredField("activateCraftingButton");
            type.getDeclaredField("craftingActive");
            var packet = Class.forName("com.molox.createimp.network.TemplatePanelConfigurationPacket", false, type.getClassLoader());
            for (var name : List.of("position", "address", "inputAmounts", "outputAmount", "removeConnection", "craftingArrangement"))
                packet.getMethod(name);
        }
    }

    private AddonPage(PanelInteraction interaction, ClientFactoryLevel level, Gauge gauge, String address, int width, int height) throws ReflectiveOperationException {
        this.interaction = interaction;
        this.gauge = gauge;
        detached = display(level, gauge, address);
        screen = (Screen) screenType(gauge.fluid() != null).getConstructor(detached.getClass()).newInstance(detached);
        send = gauge.fluid() == null ? screen.getClass().getDeclaredMethod("sendIt", TemplateEdit.Fields.POS, boolean.class)
                : screen.getClass().getDeclaredMethod("sendIt");
        send.setAccessible(true);
        ((Host) screen).factoryController$attach(this);
        screen.init(Minecraft.getInstance(), width, height);
        if (!interaction.bound() || !address.equals(((EditBox) read(screen, "addressBox")).getValue()))
            throw new IllegalStateException("Native form or address was not restored");
    }

    static FilteringBehaviour display(ClientFactoryLevel level, Gauge gauge, String address) throws ReflectiveOperationException {
        var original = Objects.requireNonNull(level.behaviour(gauge.key()));
        var slot = gauge.key().slot();
        var board = original.blockEntity;
        FilteringBehaviour detached;
        if (gauge.fluid() != null) {
            if (!(original instanceof FactoryPanelBehaviour panel) || !FluidGauges.fluid(panel)) throw FluidGauges.unsupported();
            var local = (FactoryPanelBehaviour) original.getClass().getConstructor(FactoryPanelBlockEntity.class, PanelSlot.class)
                    .newInstance(panel.panelBE(), slot);
            var root = new net.minecraft.nbt.CompoundTag();
            root.put(slot.getSerializedName(), gauge.display(level.registryAccess()));
            local.read(root, level.registryAccess(), true);
            if (!FluidGauges.fluid(local) || local.getFilter().isEmpty()) throw FluidGauges.unsupported();
            NativeForm.wire(local, gauge);
            local.recipeAddress = address;
            detached = local;
        } else {
            var nativeSlot = original.getClass().getField("slot").get(original);
            detached = (FilteringBehaviour) original.getClass().getConstructor(board.getClass(), TemplateEdit.Fields.SLOT)
                    .newInstance(board, nativeSlot);
            var root = new net.minecraft.nbt.CompoundTag();
            root.put(slot.getSerializedName(), ClientFactoryLevel.templateTag(gauge, level.registryAccess()));
            detached.read(root, level.registryAccess(), true);
            TemplateEdit.Fields.CRAFT.set(detached, gauge.displayCraft());
            TemplateEdit.Fields.ADDRESS.set(detached, address);
        }
        if (detached.getWorld() != level || !detached.isActive()) throw new IllegalStateException("Not a mirror");
        return detached;
    }

    public void bind() {
        try {
            boolean template = gauge.fluid() == null;
            interaction.bind((IconButton) read(screen, "confirmButton"), (IconButton) read(screen, "newInputButton"),
                    (IconButton) read(screen, "relocateButton"), (IconButton) read(screen, "deleteButton"),
                    template ? (IconButton) read(screen, "activateCraftingButton") : null,
                    template && (boolean) read(screen, "craftingActive"), this::sendNative);
        } catch (ReflectiveOperationException error) { throw new IllegalStateException(error); }
    }

    public void close() { interaction.close(); }

    private void sendNative() {
        try {
            if (gauge.fluid() == null) send.invoke(screen, null, false);
            else send.invoke(screen);
        } catch (ReflectiveOperationException failure) { interaction.flash("changed"); }
    }

    public void capture(CustomPacketPayload packet) {
        try {
            boolean resource = gauge.fluid() != null;
            if (!resource && packet.getClass().getName().equals("com.molox.createimp.network.SaveTemplatePanelDemandModePacket"))
                return; // Native button already changed the detached behaviour. Commit it with the form.
            interaction.capture(packet, !resource && TemplateEdit.Fields.DEMAND.getBoolean(detached),
                    resource ? (FactoryPanelBehaviour) detached : null);
        } catch (ReflectiveOperationException failure) { interaction.flash("changed"); }
    }

    static void updateDraft(FactoryPanelBehaviour panel, PanelPacket packet) {
        if (!packet.fluid().apply(panel)) throw FluidGauges.unsupported();
        panel.recipeAddress = packet.address();
        panel.promiseClearingInterval = packet.expiry();
    }
}
