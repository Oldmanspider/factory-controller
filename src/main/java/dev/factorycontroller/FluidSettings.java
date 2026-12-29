package dev.factorycontroller;

import java.util.Map;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBehaviour;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlockEntity;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.server.level.ServerPlayer;

/** Native resource units, not Create's stack multiplier. No resource payload, timer or network key. */
record FluidSettings(int target, int threshold, int limit, int extra, boolean expanded) {
    static final int MAX = 10_000_000;
    FluidSettings {
        if (target < 0 || target > MAX || threshold < 0 || threshold > MAX || limit < -1 || limit > MAX
                || extra < 0 || extra > MAX) throw FluidGauges.unsupported();
    }

    static FluidSettings capture(FactoryPanelBehaviour panel) {
        if (!FluidGauges.fluid(panel)) return null;
        try {
            return new FluidSettings(panel.getAmount(), (int) Access.threshold.invoke(panel), (int) Access.limit.invoke(panel),
                    (int) Access.extra.invoke(panel), (boolean) Access.expanded.invoke(panel));
        } catch (ReflectiveOperationException error) { throw FluidGauges.unsupported(); }
    }

    static void verify() {
        if (Access.threshold.getReturnType() != int.class || Access.limit.getReturnType() != int.class
                || Access.extra.getReturnType() != int.class || Access.expanded.getReturnType() != boolean.class)
            throw new IllegalStateException("ResourceFactoryPanelBehaviour fluidlogistics$ settings getter type");
    }

    private static final class Access {
        static final java.lang.reflect.Method threshold = method("getRestockThreshold"), limit = method("getPromiseLimit"),
                extra = method("getAdditionalStock"), expanded = method("enhancementsVisible"),
                setTarget = method("setTargetAmount", int.class), setThreshold = method("setRestockThreshold", int.class),
                setLimit = method("setPromiseLimit", int.class), setExtra = method("setAdditionalStock", int.class),
                setExpanded = method("setEnhancementsVisible", boolean.class);
        private static java.lang.reflect.Method method(String name, Class<?>... args) {
            try { return Class.forName(FluidGauges.PANEL).getMethod("fluidlogistics$" + name, args); }
            catch (ReflectiveOperationException error) { throw new IllegalStateException("FluidLogistics settings: " + name, error); }
        }
    }

    // FluidLogistics cancels Create's ordinary settings for resource slots. Use its public local
    // entry on the staged board, never its network handler or a lookup in the actor's level.
    boolean configure(ServerPlayer actor, FactoryPanelBehaviour panel, PanelForm form, String address,
                      Map<FactoryPanelPosition, Integer> amounts, FactoryPanelPosition drop) {
        if (!(panel.getWorld() instanceof FactoryLevel) || !FluidGauges.fluid(panel)) return false;
        boolean reset = form.operation() == PanelForm.Operation.RESET;
        try {
            var config = Class.forName("com.yision.fluidlogistics.api.factorygauge.FactoryGaugeConfiguration");
            var packet = Class.forName("com.yision.fluidlogistics.content.logistics.factoryGauge.network.ResourceFactoryGaugeConfigurePacket");
            var settings = config.getConstructor(FactoryPanelPosition.class, String.class, Map.class, int.class, int.class,
                    int.class, int.class, int.class, int.class, boolean.class, FactoryPanelPosition.class,
                    boolean.class, boolean.class, boolean.class).newInstance(panel.getPanelPosition(), address, amounts,
                    form.output(), target, form.expiration(), threshold, limit, extra, expanded, drop, false, reset,
                    form.operation() == PanelForm.Operation.UNLINK_ALL);
            packet.getMethod("applySettings", ServerPlayer.class, FactoryPanelBlockEntity.class, config)
                    .invoke(null, actor, panel.panelBE(), settings);
            panel.forceClearPromises = false;
            if (reset) return panel.recipeAddress.isEmpty() && panel.getFilter().isEmpty() && panel.targetedBy.isEmpty();
            return address.equals(panel.recipeAddress) && form.output() == panel.recipeOutput
                    && form.expiration() == panel.promiseClearingInterval && equals(capture(panel));
        } catch (ReflectiveOperationException failure) { throw FluidGauges.unsupported(); }
    }

    boolean apply(FactoryPanelBehaviour panel) {
        if (!FluidGauges.fluid(panel)) return false;
        try {
            Access.setTarget.invoke(panel, target);
            Access.setThreshold.invoke(panel, threshold);
            Access.setLimit.invoke(panel, limit);
            Access.setExtra.invoke(panel, extra);
            Access.setExpanded.invoke(panel, expanded);
            return equals(capture(panel));
        } catch (ReflectiveOperationException error) { throw FluidGauges.unsupported(); }
    }

    void display(CompoundTag slot, int stored, int promised, int unloaded) {
        slot.putString("CFLGaugeType", FluidGauges.TYPE.toString());
        var settings = new CompoundTag();
        settings.putInt("LastStored", stored);
        settings.putInt("LastPromised", promised);
        settings.putInt("LastUnloadedLinks", unloaded);
        settings.putInt("RestockThreshold", threshold);
        settings.putInt("PromiseLimit", limit);
        settings.putInt("AdditionalStock", extra);
        settings.putBoolean("EnhancementsVisible", expanded);
        slot.put("CFLResourceGauge", settings);
    }

    static FluidSettings read(RegistryFriendlyByteBuf buf) {
        return new FluidSettings(SnapshotCodec.integer(buf), SnapshotCodec.integer(buf), SnapshotCodec.integer(buf) - 1,
                SnapshotCodec.integer(buf), buf.readBoolean());
    }
    void write(RegistryFriendlyByteBuf buf) {
        buf.writeVarInt(target).writeVarInt(threshold).writeVarInt(limit + 1).writeVarInt(extra).writeBoolean(expanded);
    }
}
