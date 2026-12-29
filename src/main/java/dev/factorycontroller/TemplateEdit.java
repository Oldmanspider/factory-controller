package dev.factorycontroller;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock.PanelSlot;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition;
import com.simibubi.create.foundation.blockEntity.behaviour.filtering.FilteringBehaviour;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.ItemStack;

/** Local equivalent of the world lookup in Improve's configuration packet. No ServerPlayer or host coordinates. */
final class TemplateEdit {
    private TemplateEdit() {}
    static final class Fields {
        static final Class<?> TYPE = type("Behaviour"), POS = type("Position"), SLOT = type("Block$PanelSlot");
        static final Field STOCK = field(TYPE, "lastReportedLevelInStorage"), CRAFT = field(TYPE, "activeCraftingArrangement"),
                DEMAND = field(TYPE, "demandMode"), ADDRESS = field(TYPE, "recipeAddress"), OUTPUT = field(TYPE, "recipeOutput"),
                INPUTS = field(TYPE, "targetedBy"), TARGETS = field(TYPE, "targeting"), AMOUNT = field(type("Connection"), "amount"),
                FROM = field(type("Connection"), "from"), NETWORK = field(TYPE, "network");
        private static Class<?> type(String name) {
            try { return Class.forName(Templates.ROOT + name); }
            catch (ClassNotFoundException e) { throw new IllegalStateException(Templates.ROOT + name, e); }
        }
        private static Field field(Class<?> type, String name) {
            try { return type.getField(name); }
            catch (NoSuchFieldException e) { throw new IllegalStateException(type.getName() + "." + name, e); }
        }
    }

    static void verify() throws ReflectiveOperationException {
        if (!TemplateOrders.Isolated.class.isAssignableFrom(Fields.TYPE))
            throw new IllegalStateException("TemplateRegistryMixin missing on " + Fields.TYPE.getName());
        if (!PanelMove.Local.class.isAssignableFrom(Fields.TYPE))
            throw new IllegalStateException("PanelMoveMixin missing on " + Fields.TYPE.getName());
        Fields.TYPE.getMethod("addConnection", Fields.POS);
        Fields.TYPE.getMethod("moveTo", Fields.POS, net.minecraft.server.level.ServerPlayer.class);
        Fields.TYPE.getDeclaredField("NETWORK_REGISTRY");
        Fields.POS.getConstructor(BlockPos.class, Fields.SLOT);
        Class.forName(Templates.ROOT + "BlockEntity").getField("panels");
    }

    static FactoryPanelPosition key(Object nativeKey) throws ReflectiveOperationException {
        var pos = (BlockPos) Fields.POS.getMethod("pos").invoke(nativeKey);
        var slot = (Enum<?>) Fields.POS.getMethod("slot").invoke(nativeKey);
        return new FactoryPanelPosition(pos, PanelSlot.valueOf(slot.name()));
    }
    @SuppressWarnings({"unchecked", "rawtypes"})
    static Object position(FactoryPanelPosition key) throws ReflectiveOperationException {
        return Fields.POS.getConstructor(BlockPos.class, Fields.SLOT).newInstance(key.pos(),
                Enum.valueOf((Class) Fields.SLOT, key.slot().name()));
    }

    @SuppressWarnings("unchecked")
    static String apply(FactoryWorld world, Templates.Board board, GaugeAction edit, ItemStack sample) {
        var key = edit.target();
        var panel = PanelSession.source(world, key);
        if (world.published() || world.running() || panel == null || panel != board.slots.get(key.slot())) return "changed";
        try {
            var current = (List<ItemStack>) Fields.CRAFT.get(panel);
            boolean crafting = !current.isEmpty();
            if (edit.kind() == GaugeAction.Kind.ADDRESS) {
                Fields.ADDRESS.set(panel, edit.text());
                return "";
            }
            if (edit.kind() == GaugeAction.Kind.PICK_FILTER || edit.kind() == GaugeAction.Kind.FILTER) {
                if (!panel.getFilter().isEmpty() || sample.isEmpty() || crafting || GaugeEditor.usedInCraft(world, key.pos(), key.slot())) return "changed";
                if (!panel.setFilter(sample)) return "gauge_sample";
                Fields.STOCK.setInt(panel, 0);
                return "";
            }
            if (panel.getFilter().isEmpty()) return "changed";
            var inputs = (Map<?, ?>) Fields.INPUTS.get(panel);
            if (edit.kind() == GaugeAction.Kind.CONNECT) {
                var from = edit.source();
                var other = PanelSession.source(world, from);
                if (crafting || inputs.size() >= 9 || from.equals(key) || other == null || !other.isActive() || other.getFilter().isEmpty()
                        || other instanceof com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBehaviour gauge && gauge.panelBE().restocker
                        || !GaugeEditor.compatible(world, key.pos(), from.pos(), false)) return "gauge_wire";
                var address = position(from);
                if (inputs.containsKey(address)) return "gauge_wire";
                Fields.TYPE.getMethod("addConnection", Fields.POS).invoke(panel, address);
                if (!inputs.containsKey(address)) return "gauge_wire";
                Fields.AMOUNT.setInt(inputs.get(address), edit.value());
            } else if (edit.kind() == GaugeAction.Kind.CONFIGURE) {
                var form = edit.form();
                if (form.fluid() != null || form.expiration() != -1 || form.operation() == PanelForm.Operation.UNLINK_ALL
                        || form.inputs().size() != inputs.size()) return "changed";
                var filters = new ArrayList<ItemStack>();
                for (var input : form.inputs()) {
                    var edge = inputs.get(position(input.key()));
                    var other = PanelSession.source(world, input.key());
                    if (edge == null || other == null || !other.isActive() || other.getFilter().isEmpty()) return "gauge_wire";
                    if (form.preserveCraft() && input.amount() != Fields.AMOUNT.getInt(edge)) return "gauge_craft";
                    Fields.AMOUNT.setInt(edge, input.amount());
                    filters.add(other.getFilter());
                }
                if (form.operation() == PanelForm.Operation.RESET) {
                    if (GaugeEditor.usedInCraft(world, key.pos(), key.slot())) return "gauge_craft";
                    Fields.TYPE.getMethod("disconnectAll").invoke(panel);
                    if (!panel.setFilter(ItemStack.EMPTY)) return "gauge_sample";
                    Fields.STOCK.setInt(panel, 0);
                    Fields.ADDRESS.set(panel, "");
                    Fields.OUTPUT.setInt(panel, 1);
                    Fields.CRAFT.set(panel, List.of());
                    Fields.DEMAND.setBoolean(panel, false);
                } else {
                    var craft = form.arrangement(filters, current, Fields.OUTPUT.getInt(panel));
                    if (craft == null) return "gauge_craft";
                    if (form.operation() == PanelForm.Operation.DROP) {
                        if (inputs.remove(position(edit.source())) == null) return "gauge_wire";
                        var upstream = world.templateAt(edit.source().pos());
                        if (upstream != null) ((Set<?>) Fields.TARGETS.get(upstream.slots.get(edit.source().slot()))).remove(position(key));
                    }
                    Fields.CRAFT.set(panel, craft);
                    Fields.ADDRESS.set(panel, edit.addressOr((String) Fields.ADDRESS.get(panel)));
                    Fields.OUTPUT.setInt(panel, form.output());
                    boolean demand = form.demand() && !inputs.isEmpty();
                    if (demand && !Fields.DEMAND.getBoolean(panel) && !enabled()) return "addon_improve";
                    Fields.DEMAND.setBoolean(panel, demand);
                }
            } else return "changed";
            refresh(board, key.slot());
            return edit.kind() != GaugeAction.Kind.CONNECT || validChains(world) ? "" : "gauge_wire";
        } catch (ReflectiveOperationException failure) { return "addon_improve"; }
    }

    static void refresh(Templates.Board board, PanelSlot slot) throws ReflectiveOperationException {
        var panel = board.slots.get(slot);
        var keys = new ArrayList<FactoryPanelPosition>();
        var amounts = new ArrayList<Integer>();
        for (var entry : ((Map<?, ?>) Fields.INPUTS.get(panel)).entrySet()) {
            keys.add(key(entry.getKey()));
            amounts.add(Fields.AMOUNT.getInt(entry.getValue()));
        }
        board.inputs.put(slot, List.copyOf(keys));
        board.amounts.put(slot, List.copyOf(amounts));
        board.outputs.put(slot, Fields.OUTPUT.getInt(panel));
    }

    private static boolean enabled() throws ReflectiveOperationException {
        var config = Class.forName("com.molox.createimp.CreateImp").getMethod("getConfig").invoke(null);
        var functions = config.getClass().getField("functionConfig").get(config);
        var flags = functions.getClass().getField("featureToggles").get(functions);
        return flags.getClass().getField("templateDemandModeEnabled").getBoolean(flags);
    }

    // Bound the same expanded template graph on import and manual editing, before Improve recurses.
    static boolean validChains(FactoryWorld world) {
        var edges = new HashMap<FactoryPanelPosition, List<FactoryPanelPosition>>();
        for (var board : world.templates()) for (var entry : board.inputs.entrySet()) {
            if (board.slots.get(entry.getKey()).isActive())
                edges.put(new FactoryPanelPosition(board.entity.getBlockPos(), entry.getKey()), entry.getValue());
        }
        var seen = new HashMap<FactoryPanelPosition, Chain>();
        long total = 0;
        for (var key : edges.keySet()) {
            var chain = depth(key, edges, seen, 0);
            if (chain == null || (total += chain.visits()) > 262144) return false;
        }
        return true;
    }
    private record Chain(int length, int visits) {}
    private static Chain depth(FactoryPanelPosition key, Map<FactoryPanelPosition, List<FactoryPanelPosition>> edges,
                               Map<FactoryPanelPosition, Chain> seen, int level) {
        if (level >= 64) return null;
        if (seen.containsKey(key)) return seen.get(key);
        seen.put(key, null);
        int length = 1, visits = 1;
        for (var from : edges.get(key)) {
            if (!edges.containsKey(from)) { visits++; continue; }
            var child = depth(from, edges, seen, level + 1);
            if (child == null) return null;
            length = Math.max(length, child.length() + 1);
            visits += child.visits();
        }
        if (visits > 16384 || length > 64) return null;
        var result = new Chain(length, visits);
        seen.put(key, result);
        return result;
    }
}
