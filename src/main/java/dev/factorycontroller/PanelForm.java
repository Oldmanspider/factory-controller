package dev.factorycontroller;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBehaviour;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelConfigurationPacket;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.world.item.ItemStack;

/** One form is one revision. Grid entries reference existing inputs, never client item stacks. */
record PanelForm(Operation operation, int output, int expiration, List<Input> inputs, List<Integer> grid,
                 boolean demand, boolean preserveCraft, FluidSettings fluid) {
    PanelForm(Operation operation, int output, int expiration, List<Input> inputs, List<Integer> grid,
              boolean demand, boolean preserveCraft) {
        this(operation, output, expiration, inputs, grid, demand, preserveCraft, null);
    }
    enum Operation { SAVE, DROP, RESET, UNLINK_ALL }
    record Input(FactoryPanelPosition key, int amount) {}

    // Pattern size is independent of Create's limit of nine distinct incoming connections.
    static final int MAX_CELLS = 81;
    static boolean validSize(int size) {
        int side = (int) Math.sqrt(size);
        return size == 0 || size >= 9 && size <= MAX_CELLS && side * side == size;
    }

    static boolean largeEnabled() {
        try {
            var compat = Class.forName("com.molox.createimp.compat.cybergoggles.CyberGogglesCompat");
            return Boolean.TRUE.equals(compat.getMethod("isLargeCraftingEnabled").invoke(null));
        } catch (ReflectiveOperationException | LinkageError unavailable) { return false; }
    }

    PanelForm {
        inputs = List.copyOf(inputs);
        grid = List.copyOf(grid);
        int max = fluid == null ? 64 : FluidSettings.MAX;
        if (operation == null || output < 1 || output > max || expiration < -1 || expiration > 30
                || fluid != null && (demand || !grid.isEmpty())
                || inputs.size() > 9 || inputs.stream().map(Input::key).distinct().count() != inputs.size()
                || inputs.stream().anyMatch(i -> i.amount < 1 || i.amount > max)
                 || !grid.isEmpty() && (preserveCraft || !validSize(grid.size()))) throw new IllegalArgumentException("Invalid panel form");
        for (int index : grid) if (index < -1 || index >= inputs.size()) throw new IllegalArgumentException("Invalid grid");
    }

    static PanelForm read(RegistryFriendlyByteBuf buf) {
        var op = buf.readEnum(Operation.class);
        var fluid = buf.readBoolean() ? FluidSettings.read(buf) : null;
        int output = SnapshotCodec.integer(buf), expiration = buf.readByte();
        var inputs = new ArrayList<Input>();
        for (int i = (int) SnapshotCodec.number(buf, 9); i > 0; i--)
            inputs.add(new Input(GaugeAction.readPanel(buf), SnapshotCodec.integer(buf)));
        var grid = new ArrayList<Integer>();
        for (int i = (int) SnapshotCodec.number(buf, MAX_CELLS); i > 0; i--) grid.add((int) buf.readByte());
        return new PanelForm(op, output, expiration, inputs, grid, buf.readBoolean(), buf.readBoolean(), fluid);
    }

    void write(RegistryFriendlyByteBuf buf) {
        buf.writeEnum(operation).writeBoolean(fluid != null);
        if (fluid != null) fluid.write(buf);
        buf.writeVarInt(output).writeByte(expiration).writeVarInt(inputs.size());
        for (var input : inputs) buf.writeBlockPos(input.key.pos()).writeEnum(input.key.slot()).writeVarInt(input.amount);
        buf.writeVarInt(grid.size());
        for (int index : grid) buf.writeByte(index);
        buf.writeBoolean(demand).writeBoolean(preserveCraft);
    }

    // null rejects the entire staged change. Only the server's actual filters can supply recipe stacks.
    List<ItemStack> arrangement(List<ItemStack> filters, List<ItemStack> current, int previousOutput) {
        if (operation == Operation.RESET) return List.of();
        if (preserveCraft) return operation != Operation.DROP && !current.isEmpty() && output == previousOutput ? current : null;
        if ((grid.size() > 9 || current.size() > 9) && !largeEnabled()) return null;
        if (grid.isEmpty()) return List.of();
        if (operation == Operation.DROP || inputs.isEmpty()) return null;
        var craft = new ArrayList<ItemStack>(grid.size());
        int[] counts = new int[inputs.size()];
        for (int index : grid) {
            if (index < 0) { craft.add(ItemStack.EMPTY); continue; }
            var stack = filters.get(index);
            if (stack.isEmpty() || FluidGauges.proxy(stack)) return null;
            craft.add(stack.copyWithCount(1));
            counts[index]++;
        }
        for (int i = 0; i < counts.length; i++) if (counts[i] != inputs.get(i).amount) return null;
        return craft;
    }

    String apply(FactoryWorld world, FactoryPanelBehaviour panel, GaugeAction edit, net.minecraft.server.level.ServerPlayer actor) {
        if (world.published() || world.running() || PanelSession.local(world, edit.target()) != panel || !PanelDevices.order(panel)) return "changed";
        if (PanelDevices.passive(panel) && (!grid.isEmpty() || demand)) return "gauge_craft";
        boolean reset = operation == Operation.RESET;
        // No client-provided width: rectangular layouts may be preserved or reset, never silently reshaped.
        if (!reset && !preserveCraft && AddonPanels.width(panel) != 0) return "gauge_craft";
        if (FluidGauges.fluid(panel) != (fluid != null)) return "addon_fluid";
        if (fluid != null && !reset && (panel.getFilter().isEmpty() || !FluidGauges.validBatch(panel, this))) return "addon_fluid";
        if (demand && !reset && panel.targetedBy.isEmpty()) return "addon_improve";
        if (reset && GaugeEditor.usedInCraft(world, edit.target().pos(), edit.target().slot())) return "gauge_craft";
        if (inputs.size() != panel.targetedBy.size()) return "changed";
        var amounts = new HashMap<FactoryPanelPosition, Integer>();
        var filters = new ArrayList<ItemStack>();
        for (var input : inputs) {
            var peer = PanelSession.local(world, input.key);
            if (!panel.targetedBy.containsKey(input.key) || peer == panel || !PanelDevices.ingredient(peer)) return "gauge_wire";
            if (preserveCraft && panel.targetedBy.get(input.key).amount != input.amount) return "gauge_craft";
            amounts.put(input.key, input.amount);
            filters.add(peer.getFilter());
        }
        var drop = operation == Operation.DROP ? edit.source() : null;
        if (drop != null && !amounts.containsKey(drop)) return "gauge_wire";
        var craft = arrangement(filters, panel.activeCraftingArrangement, panel.recipeOutput);
        if (craft == null || !grid.isEmpty() && (panel.getFilter().isEmpty() || panel.panelBE().restocker)) return "gauge_craft";
        String address = edit.addressOr(panel.recipeAddress);
        if (fluid != null) return fluid.configure(actor, panel, this, address, amounts, drop) ? "" : "addon_fluid";
        new LocalSettings(edit.target(), address, amounts, craft, output, expiration, drop, reset,
                operation == Operation.UNLINK_ALL).apply(actor, panel);
        if (!reset && !address.equals(panel.recipeAddress)) return "changed";
        if (reset) AddonPanels.resetWidth(panel);
        return AddonPanels.setDemand(panel, !reset && !panel.targetedBy.isEmpty() && demand) ? "" : "addon_improve";
    }

    /** Call Create's settings implementation on the staged BE, not the packet handler/world lookup. */
    private static final class LocalSettings extends FactoryPanelConfigurationPacket {
        LocalSettings(FactoryPanelPosition key, String address, Map<FactoryPanelPosition, Integer> amounts,
                      List<ItemStack> craft, int output, int expiration, FactoryPanelPosition drop, boolean reset, boolean unlink) {
            super(key, address, amounts, craft, output, expiration, drop, false, reset, unlink);
        }
        void apply(net.minecraft.server.level.ServerPlayer actor, FactoryPanelBehaviour panel) {
            applySettings(actor, panel.panelBE());
            panel.forceClearPromises = false; // Never let a preview action cancel live network promises.
        }
    }
}
