package dev.factorycontroller;

import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBehaviour;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelConnection;
import net.liukrast.deployer.lib.mixinExtensions.FPCExtension;
import net.liukrast.deployer.lib.registry.DeployerPanelConnections;
import net.liukrast.deployer.lib.logistics.board.AbstractPanelBehaviour;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtOps;

/** Deployer owns the available ports, value collection and propagation. We constrain the graph. */
final class NativeSignals {
    private static final String[] IDS = {"deployer:redstone", "deployer:numbers", "deployer:string", "deployer:stock_connection"};
    private static net.liukrast.deployer.lib.logistics.board.connection.PanelConnection<?> port(int id) {
        return switch (id) {
            case 0 -> DeployerPanelConnections.REDSTONE.get();
            case 1 -> DeployerPanelConnections.NUMBERS.get();
            case 2 -> DeployerPanelConnections.STRING.get();
            case 3 -> DeployerPanelConnections.STOCK_CONNECTION.get();
            default -> throw new IllegalArgumentException("Invalid panel port");
        };
    }
    private static boolean supports(AbstractPanelBehaviour from, AbstractPanelBehaviour to, int id) {
        return from.getOutputConnections().contains(port(id)) && to.getInputConnections().contains(port(id));
    }
    static int select(FactoryPanelBehaviour from, FactoryPanelBehaviour to) {
        if (!(from instanceof AbstractPanelBehaviour p) || !(to instanceof AbstractPanelBehaviour target)
                || !NativeSlots.type(p).feeds(NativeSlots.type(target))) return -1;
        var sink = NativeSlots.type(target);
        if (!sink.extended() && !NativeSlots.type(p).extended()) return supports(p, target, 0) ? 0 : -1;
        if (target.canConnect(p) != null) return -1;
        if ((sink.path.equals("nixie") || sink.path.equals("string")) && supports(p, target, 2)) return 2;
        if (supports(p, target, 1)) return 1;
        if (supports(p, target, 0)) return 0;
        if (supports(p, target, 2)) return 2;
        return supports(p, target, 3) ? 3 : -1;
    }
    static void bind(FactoryPanelConnection edge, int id) {
        ((FPCExtension) edge).deployer$setLinkMode(port(id));
    }
    static boolean stock(FactoryPanelConnection edge) { return edge.amount > 0 && edge.amount <= 64 && channel(edge) == 3; }
    private static int channel(FactoryPanelConnection edge) {
        var mode = ((FPCExtension) edge).deployer$getLinkMode();
        for (int i = 0; i < IDS.length; i++) if (mode == port(i)) return i;
        throw new IllegalArgumentException("Unreviewed signal connection");
    }
    // Positive topology tokens fit the existing quantity envelope. No actual signal values are sent.
    static int token(FactoryPanelConnection edge) {
        if (edge.amount < 0 || edge.amount > 14) throw new IllegalArgumentException("Signal index");
        return 1 + channel(edge) * 15 + edge.amount;
    }
    static void preview(FactoryPanelBehaviour panel, FactorySnapshot.Gauge gauge) {
        for (int i = 0; i < gauge.inputs().size(); i++) {
            int token = gauge.inputAmounts().get(i) - 1;
            var key = gauge.inputs().get(i);
            var edge = new FactoryPanelConnection(key, token % 15);
            bind(edge, token / 15);
            panel.targetedBy.put(key, edge);
        }
    }
    static boolean indexed(FactoryPanelBehaviour panel) {
        return switch (NativeSlots.type(panel).path) {
            case "string", "expression", "comparator" -> true;
            default -> false;
        };
    }
    static boolean canAdd(FactoryWorld world, FactoryPanelBehaviour source, FactoryPanelBehaviour target) {
        var seen = new java.util.IdentityHashMap<FactoryPanelBehaviour,Integer>();
        // Check before Deployer calls onConnectionAdded. A relay's empty output side will
        // start pointing at the new input, even though the input map has not changed yet.
        seen.put(target, 33);
        var other = NativeCorners.pair(target);
        if (other != null) seen.put(PanelSession.local(world, other), 33);
        return depth(world, source, seen, 1) < 32;
    }
    // Bound recursion on hosts where Deployer has no server update queue. Check the incoming graph
    // directly; the reverse index is still under construction during world restore.
    static boolean safe(FactoryWorld world, FactoryPanelBehaviour to) {
        return depth(world, to, new java.util.IdentityHashMap<>(), 0) <= 32;
    }
    private static int depth(FactoryWorld world, FactoryPanelBehaviour node,
                             java.util.IdentityHashMap<FactoryPanelBehaviour,Integer> seen, int level) {
        if (level > 32 || node == null) return 33;
        Integer prior = seen.putIfAbsent(node, 33);
        if (prior != null) return prior;
        int longest = 0;
        var pair = NativeCorners.pair(node);
        if (pair != null && node.targetedBy.isEmpty()) {
            var input = PanelSession.local(world, pair);
            if (input == null) return 33;
            if (!input.targetedBy.isEmpty()) longest = 1 + depth(world, input, seen, level + 1);
        }
        for (var key : node.targetedBy.keySet()) {
            longest = Math.max(longest, 1 + depth(world, PanelSession.local(world, key), seen, level + 1));
            if (longest > 32) return 33;
        }
        seen.put(node, longest);
        return longest;
    }
    static boolean index(FactoryWorld world, FactoryPanelBehaviour to) {
        if (!NativeCorners.valid(world, to) || !to.targetedBy.isEmpty() && !safe(world, to)) return false;
        int used = 0;
        for (var entry : to.targetedBy.entrySet()) {
            var edge = entry.getValue();
            var from = PanelSession.local(world, entry.getKey());
            if (!entry.getKey().equals(edge.from) || select(from, to) != channel(edge)
                    || !GaugeEditor.compatible(world, to.getPos(), from.getPos(), false)) return false;
            if (indexed(to)) {
                if (edge.amount < 0 || edge.amount > 14 || (used & 1 << edge.amount) != 0) return false;
                used |= 1 << edge.amount;
            } else if (edge.amount != 1) return false;
            if (edge.cachedSource.get() != from) edge.cachedSource.clear();
            from.targeting.add(to.getPanelPosition());
        }
        for (var key : to.targeting) {
            var consumer = PanelSession.local(world, key);
            if (PanelDevices.ingredient(to) && PanelDevices.order(consumer)) {
                var edge = consumer.targetedBy.get(to.getPanelPosition());
                if (edge == null || !stock(edge)) return false;
                continue;
            }
            if (select(to, consumer) < 0 || !consumer.targetedBy.containsKey(to.getPanelPosition())) return false;
        }
        return true;
    }
    static void write(FactoryPanelBehaviour panel, CompoundTag tag) {
        if (panel.targetedBy.isEmpty()) return;
        var wires = new ListTag();
        for (var edge : panel.targetedBy.values()) {
            if (PanelDevices.passive(panel)) {
                if (!stock(edge)) throw new IllegalArgumentException("Invalid stock input");
            } else token(edge);
            wires.add(FactoryPanelConnection.CODEC.encodeStart(NbtOps.INSTANCE, edge).getOrThrow());
        }
        tag.put("SignalInputs", wires);
    }
    static void read(FactoryPanelBehaviour panel, CompoundTag tag) {
        if (!tag.contains("SignalInputs")) return;
        if (!(tag.get("SignalInputs") instanceof ListTag wires) || wires.isEmpty() || wires.size() > 9)
            throw new IllegalArgumentException("Invalid native signal list");
        for (int i = 0; i < wires.size(); i++) {
            var entry = wires.getCompound(i);
            String name = entry.getString("deployer$id");
            if (name.isEmpty() && PanelDevices.passive(panel)) name = IDS[3];
            if (!java.util.Arrays.asList(IDS).contains(name)) throw new IllegalArgumentException("Unknown signal channel");
            var edge = BoardData.connection(entry, name);
            if (!IDS[channel(edge)].equals(name) || panel.targetedBy.putIfAbsent(edge.from, edge) != null)
                throw new IllegalArgumentException("Invalid native signal");
        }
    }
}
