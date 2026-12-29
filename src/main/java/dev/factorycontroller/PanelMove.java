package dev.factorycontroller;

import java.util.Map;
import java.util.Set;

import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBehaviour;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition;
import com.simibubi.create.foundation.blockEntity.behaviour.filtering.FilteringBehaviour;
import net.minecraft.server.level.ServerPlayer;

/** Called only on LayoutBook's disposable edit copy. Native moveTo returns void, including
 * on rejection, and may create the destination before checking the lengths of the wires. */
public final class PanelMove {
    private PanelMove() {}
    public interface Local {}
    public static boolean virtual(Object panel) {
        return panel instanceof FilteringBehaviour behaviour && behaviour.getWorld() instanceof FactoryLevel;
    }

    static String apply(FactoryWorld world, FactoryPanelPosition from, FactoryPanelPosition to) {
        if (world.published() || world.running() || from.equals(to) || !AddonPanels.canPublish(world)) return "changed";
        if (PanelDevices.twin(world.panelAt(to))) return "slot_occupied";
        if (world.boardAt(from.pos()) != null && world.boardAt(from.pos()).panels.values().stream().anyMatch(PanelDevices::twin))
            return "gauge_move";
        var panel = PanelSession.source(world, from);
        if (panel instanceof FactoryPanelBehaviour ordinary && PanelDevices.custom(ordinary)) return "gauge_move";
        if (!(panel instanceof Local) || !panel.isActive() || !virtual(panel) || !panel.getPos().equals(from.pos())) return "changed";
        var level = (FactoryLevel) panel.getWorld();
        var state = world.getBlockState(from.pos());
        var next = world.getBlockState(to.pos());
        var face = FactoryPanelBlock.connectedDirection(state);
        if (from.pos().get(face.getAxis()) != to.pos().get(face.getAxis()) || !level.isLoaded(to.pos())) return "gauge_move";
        int before = FactoryMaterials.activeSlots(world, from.pos()), dest = FactoryMaterials.activeSlots(world, to.pos());
        int a = 1 << from.slot().ordinal(), b = 1 << to.slot().ordinal();
        if ((dest & b) != 0) return "slot_occupied";
        if (next.isAir()) {
            if (!world.fits(to.pos()) || !state.canSurvive(level, to.pos())) return "gauge_move";
            if (before != a && (world.positionsView().size() >= FactoryLimits.blocks()
                    || world.boards().size() + world.templates().size() >= FactoryImporter.MAX_PANELS)) return "limit";
        } else if (next != state) return "gauge_move";
        if (world.boardAt(to.pos()) != null && world.boardAt(to.pos()).restocker) return "gauge_move";
        // A dangling edge on an older layout must not silently bind to a new ingredient.
        for (var template : world.templates()) for (var entry : template.inputs.entrySet())
            if (template.slots.get(entry.getKey()).isActive() && entry.getValue().contains(to)) return "gauge_wire";
        try {
            if (panel instanceof FactoryPanelBehaviour gauge) {
                var board = gauge.panelBE();
                if (board.restocker || !world.frequency().equals(gauge.network)) return "gauge_move";
                // Consumers own the authoritative input. Old saves can lack a reverse edge.
                gauge.targeting.clear();
                for (var other : world.boards()) for (var peer : other.panels.values()) if (peer.isActive()) {
                    if (peer.targetedBy.containsKey(to)) return "gauge_wire";
                    if (peer.targetedBy.containsKey(from)) gauge.targeting.add(peer.getPanelPosition());
                }
                gauge.moveTo(to, null);
                if (world.panelAt(to) != gauge || !to.equals(gauge.getPanelPosition())) return "gauge_move";
                AddonPanels.moved(board, from.slot(), gauge.panelBE(), to.slot());
                for (var key : gauge.targeting) {
                    var peer = world.panelAt(key);
                    if (peer == null || !peer.targetedBy.containsKey(to) || !to.equals(peer.targetedBy.get(to).from)) return "gauge_wire";
                }
            } else {
                if (!world.frequency().equals(TemplateEdit.Fields.NETWORK.get(panel))) return "changed";
                TemplateEdit.Fields.TYPE.getMethod("moveTo", TemplateEdit.Fields.POS, ServerPlayer.class)
                        .invoke(panel, TemplateEdit.position(to), null);
                world.templateAt(from.pos()).bindSlots();
                if (world.templateAt(to.pos()) == null) return "gauge_move";
                world.templateAt(to.pos()).bindSlots();
                if (PanelSession.source(world, to) != panel) return "gauge_move";
            }
            if (panel.blockEntity != level.getBlockEntity(to.pos()) || !panel.isActive()
                    || FactoryMaterials.activeSlots(world, from.pos()) != ((before & ~a) | (from.pos().equals(to.pos()) ? b : 0))
                    || FactoryMaterials.activeSlots(world, to.pos()) != ((dest | b) & (from.pos().equals(to.pos()) ? ~a : ~0)))
                return "gauge_move";
            if (!world.templates().isEmpty() && !refreshTemplates(world, from, to)) return "gauge_wire";
            world.materials.relocate(from, to, before, dest);
            if (!from.pos().equals(to.pos()) && before == a) {
                // Only a whole board moving into air can retain its board-wide order address.
                var address = next.isAir() ? level.orders.address(from.pos()) : null;
                if (!world.removeBlock(from.pos())) return "changed";
                if (address != null) {
                    level.orders.remove(to.pos());
                    level.orders.add(panel.blockEntity, address);
                }
            }
            return "";
        } catch (ReflectiveOperationException | RuntimeException failure) {
            com.mojang.logging.LogUtils.getLogger().error("Could not relocate virtual gauge {} to {}", from, to, failure);
            return "gauge_move";
        }
    }

    // Improve's global registry cannot see a paused edit copy. Repair only the local references
    // that its moveTo cannot find (ordinary producers or a missing reverse edge on older saves).
    @SuppressWarnings("unchecked")
    private static boolean refreshTemplates(FactoryWorld world, FactoryPanelPosition from, FactoryPanelPosition to)
            throws ReflectiveOperationException {
        Object oldKey = TemplateEdit.position(from), newKey = TemplateEdit.position(to);
        for (var board : world.templates()) for (var slot : board.slots.entrySet()) {
            var panel = slot.getValue();
            if (!panel.isActive()) continue;
            var inputs = (Map<Object, Object>) TemplateEdit.Fields.INPUTS.get(panel);
            var edge = inputs.remove(oldKey);
            if (edge != null) {
                if (inputs.containsKey(newKey)) return false;
                TemplateEdit.Fields.FROM.set(edge, newKey);
                inputs.put(newKey, edge);
            }
            var outputs = (Set<Object>) TemplateEdit.Fields.TARGETS.get(panel);
            if (outputs.remove(oldKey)) outputs.add(newKey);
            TemplateEdit.refresh(board, slot.getKey());
            if (board.inputs.get(slot.getKey()).contains(to) && !panel.getPos().closerThan(to.pos(), 24)) return false;
        }
        return TemplateEdit.validChains(world);
    }
}
