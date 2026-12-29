package dev.factorycontroller;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelConfigurationPacket;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.world.item.ItemStack;

/** Local projection of a completed upstream packet. Never serialized or applied to a physical BE. */
record PanelPacket(FactoryPanelPosition target, String address, Map<FactoryPanelPosition, Integer> amounts,
                   List<ItemStack> craft, int output, int expiry, FactoryPanelPosition remove,
                   boolean clear, boolean unlink, FluidSettings fluid) {
    // Create and FluidLogistics expose neither getters nor a client-side apply hook. Improve uses a record.
    // Only invoked for a user action, not during a render or server tick.
    static Object read(Object value, String name) throws ReflectiveOperationException {
        var type = value.getClass();
        if (type.isRecord()) return type.getMethod(name).invoke(value);
        var field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(value);
    }

    enum Format {
        STOCK(FactoryPanelConfigurationPacket.class.getName()),
        TEMPLATE("com.molox.createimp.network.TemplatePanelConfigurationPacket"),
        FLUID("com.yision.fluidlogistics.content.logistics.factoryGauge.network.ResourceFactoryGaugeConfigurePacket");

        private final String packetType;
        Format(String packetType) { this.packetType = packetType; }

        private FactoryPanelPosition key(Object position) throws ReflectiveOperationException {
            return this == TEMPLATE ? TemplateEdit.key(position) : (FactoryPanelPosition) position;
        }

        PanelPacket decode(CustomPacketPayload packet, FactoryPanelPosition expected) throws ReflectiveOperationException {
            if (!packet.getClass().getName().equals(packetType) || !expected.equals(key(read(packet, "position"))))
                throw new IllegalArgumentException("Unexpected native panel packet or target");
            var amounts = new LinkedHashMap<FactoryPanelPosition, Integer>();
            for (var entry : ((Map<?, ?>) read(packet, "inputAmounts")).entrySet()) {
                if (amounts.put(key(entry.getKey()), (int) entry.getValue()) != null)
                    throw new IllegalArgumentException("Duplicate native input");
            }
            var remove = read(packet, "removeConnection");
            var fluid = this == FLUID ? new FluidSettings((int) read(packet, "targetAmount"), (int) read(packet, "restockThreshold"),
                    (int) read(packet, "promiseLimit"), (int) read(packet, "additionalStock"), (boolean) read(packet, "enhancementsVisible")) : null;
            List<ItemStack> craft = this == FLUID ? List.of()
                    : ((List<?>) read(packet, "craftingArrangement")).stream().map(ItemStack.class::cast).toList();
            return new PanelPacket(expected, (String) read(packet, "address"), Map.copyOf(amounts), craft,
                    (int) read(packet, "outputAmount"), this == TEMPLATE ? -1 : (int) read(packet, "promiseClearingInterval"),
                    remove == null ? null : key(remove), this != TEMPLATE && (boolean) read(packet, "clearPromises"),
                    this != TEMPLATE && (boolean) read(packet, "redstoneReset"), fluid);
        }
    }
}
