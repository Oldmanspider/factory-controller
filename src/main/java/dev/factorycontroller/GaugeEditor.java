package dev.factorycontroller;

import java.util.Comparator;
import java.util.List;

import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBehaviour;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock.PanelSlot;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition;
import com.simibubi.create.content.redstone.link.RedstoneLinkBlock;
import com.simibubi.create.foundation.blockEntity.behaviour.ValueSettingsBehaviour.ValueSettings;
import com.simibubi.create.foundation.utility.CreateLang;
import dev.factorycontroller.GaugeAction.Kind;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;

/** Edits only a detached, paused graph. The actor is for upstream permission checks, never world lookup. */
final class GaugeEditor {
    private GaugeEditor() {}

    static String apply(FactoryWorld world, GaugeAction edit, ItemStack sample, HolderLookup.Provider registries) {
        return apply(world, edit, sample, registries, null);
    }

    static String apply(FactoryWorld world, GaugeAction edit, ItemStack sample, HolderLookup.Provider registries,
                        net.minecraft.server.level.ServerPlayer actor) {
        if (world.published() || world.running()) return "changed";
        if (edit.kind() == Kind.NATIVE) {
            if (!(registries instanceof net.minecraft.core.RegistryAccess access) || !PanelDevices.accepts(world, edit)) return "changed";
            return NativePanelEdit.submit(world, edit, access);
        }
        if (edit.kind() == Kind.MOVE) return PanelMove.apply(world, edit.target(), edit.source());
        if (edit.kind() == Kind.FILTER || edit.kind() == Kind.CHANNEL || edit.kind() == Kind.PICK_FILTER) {
            if (edit.kind() != Kind.PICK_FILTER && edit.hotbar() == -1) sample = ItemStack.EMPTY;
            else {
                if (sample.isEmpty()) return "empty_sample";
                var target = edit.kind() == Kind.CHANNEL ? null : world.panelAt(edit.target());
                if (PanelDevices.custom(target) && NativeSlots.type(target).path.equals("filter")) sample = FilterSample.ghost(sample, registries, true);
                else if (target != null && FluidGauges.fluid(target) && FluidGauges.proxy(sample)) sample = sample.copyWithCount(1);
                else sample = safeSample(sample, edit.kind() == Kind.CHANNEL, registries);
                if (sample.isEmpty()) return "gauge_sample";
            }
        }
        return change(world, edit, sample, registries, actor);
    }

    // Native support lists are runtime indexes, not independently trusted copies on disk.
    static String reindex(FactoryWorld world) {
        // Include orphan radios: removing the last board leaves no panel from which to find them.
        for (var pos : world.linkPositions()) {
            var support = world.supportAt(pos);
            if (support == null) return "gauge_wire";
            support.getLinkedPanels().clear();
        }
        for (var board : world.boards()) for (var panel : board.panels.values()) {
            if (!panel.isActive()) continue;
            if (!PanelDevices.order(panel)) {
                if (!NativeSignals.index(world, panel)) return "gauge_wire";
                continue;
            }
            if (PanelDevices.enabled()) {
                for (var from : panel.targetedBy.keySet()) {
                    var peer = world.panelAt(from);
                    if (PanelDevices.custom(peer) || PanelDevices.passive(panel)) {
                        if (!PanelDevices.ingredient(peer) || peer == panel || !compatible(world, panel.getPos(), peer.getPos(), false)
                                || !NativeSignals.stock(panel.targetedBy.get(from))) return "gauge_wire";
                        peer.targeting.add(panel.getPanelPosition());
                    }
                }
                for (var to : panel.targeting) if (PanelDevices.custom(world.panelAt(to)) && !PanelDevices.passive(world.panelAt(to))) return "gauge_wire";
            }
            for (var entry : panel.targetedByLinks.entrySet()) {
                var support = world.supportAt(entry.getKey());
                if (support == null || !entry.getKey().equals(entry.getValue().from.pos())) return "gauge_wire";
                support.connect(panel);
            }
        }
        return "";
    }

    private static String change(FactoryWorld world, GaugeAction edit, ItemStack sample, HolderLookup.Provider registries,
                                 net.minecraft.server.level.ServerPlayer actor) {
        var target = edit.target();
        var pos = target.pos();
        int value = edit.value();
        if (edit.kind() == Kind.CHANNEL || edit.kind() == Kind.MODE) {
            if (!world.linkPositions().contains(pos)) return "gauge_wire";
            if (edit.kind() == Kind.MODE) return world.setReceiver(pos, value == 1) ? "" : "changed";
            return world.configureLink(pos, value == 0 ? sample : world.channel(pos, 0),
                    value == 1 ? sample : world.channel(pos, 1)) ? "" : "gauge_wire";
        }

        var template = world.templateAt(pos);
        if (template != null) return TemplateEdit.apply(world, template, edit, sample);
        var board = world.boardAt(pos);
        if (board == null) return "changed";
        if (edit.kind() == Kind.ADD_SLOT) {
            if (world.activePanels() >= FactoryLimits.panels())
                return "limit";
            return PanelDevices.add(world, board, target.slot(), sample) ? "" : "changed";
        }
        var panel = PanelSession.local(world, target);
        if (panel == null) return "changed";
        var source = edit.source();
        if (edit.kind() == Kind.CONNECT || edit.kind() == Kind.DISCONNECT) return PanelWiring.change(world, panel, edit);
        if (PanelDevices.custom(panel)) {
            if (edit.kind() == Kind.REMOVE_SLOT) return NativeSlots.remove(world, panel);
            if (edit.kind() == Kind.FILTER || edit.kind() == Kind.PICK_FILTER)
                return NativeSlots.sample(world, panel, sample, edit.kind() == Kind.PICK_FILTER);
            if (!PanelDevices.passive(panel) || edit.kind() != Kind.CONFIGURE && edit.kind() != Kind.ADDRESS) return "addon_extra";
        }
        boolean crafting = !panel.activeCraftingArrangement.isEmpty();
        switch (edit.kind()) {
            case CONFIGURE -> { return edit.form().apply(world, panel, edit, actor); }
            case REMOVE_SLOT -> {
                if (usedInCraft(world, pos, target.slot())) return "gauge_craft";
                // removePanel -> disable -> destroy can spawn an item. Only detach native references.
                panel.disconnectAll();
                // An older save can lack a reverse index. Don't let a dangling edge silently bind
                // to a different ingredient when this slot is bought again.
                for (var other : world.boards()) for (var peer : other.panels.values()) {
                    peer.targetedBy.remove(target);
                    peer.targeting.remove(target);
                }
                // SmartBlockEntity ticks even inactive behaviours; they must not monitor or expire
                // promises for a removed filter before the next save/reload.
                if (!panel.setFilter(ItemStack.EMPTY)) return "gauge_sample";
                panel.count = 0;
                panel.activeCraftingArrangement = List.of();
                panel.recipeAddress = "";
                panel.recipeOutput = 1;
                panel.active = false;
                AddonPanels.removed(board, target.slot());
                board.lastShape = null;
                board.redraw = true;
                if (board.activePanels() == 0) {
                    world.materials.forget(pos); // Only the staging copy. Settlement reads the old receipt.
                    if (!world.removeBlock(pos)) return "changed";
                }
            }
            case FILTER, PICK_FILTER -> {
                if (edit.kind() == Kind.PICK_FILTER && (board.restocker || !panel.getFilter().isEmpty())) return "changed";
                if (crafting || usedInCraft(world, pos, target.slot())) return "gauge_craft";
                if (!panel.setFilter(sample)) return "gauge_sample";
                if (FluidGauges.fluid(panel) && !sample.isEmpty() && !FluidGauges.proxy(panel.getFilter())) return "addon_fluid";
                // Don't label the *previous* item's stock or promises as the new filter's while paused.
                var data = new CompoundTag();
                panel.write(data, registries, false);
                var report = data.getCompound(CreateLang.asId(panel.slot.name()));
                report.putInt("LastLevel", 0);
                report.putInt("LastPromised", 0);
                var resource = report.getCompound("CFLResourceGauge");
                resource.putInt("LastStored", 0);
                resource.putInt("LastPromised", 0);
                panel.read(data, registries, false);
                invalidateMonitor(panel);
            }
            case SETTINGS -> {
                if (!PanelGesture.apply(world, edit)) return "changed";
                invalidateMonitor(panel);
            }
            case TARGET, UNIT -> {
                if (FluidGauges.fluid(panel)) return "addon_fluid";
                // Create uses row zero for individual items, row one for stacks. No real player needed.
                var settings = edit.kind() == Kind.UNIT ? new ValueSettings(value == 1 ? 0 : 1, panel.getAmount())
                        : new ValueSettings(panel.upTo ? 0 : 1, value);
                panel.setValueSettings(null, settings, false);
                invalidateMonitor(panel);
            }
            case ADDRESS -> panel.recipeAddress = edit.text();
            case OUTPUT -> {
                if (crafting) return "gauge_craft";
                panel.recipeOutput = value;
            }
            case CLEAR_CRAFT -> {
                if (panel.activeCraftingArrangement.size() > 9 && !PanelForm.largeEnabled()) return "gauge_craft";
                AddonPanels.resetWidth(panel);
                panel.activeCraftingArrangement = List.of();
            }
            case LINK, UNLINK -> {
                BlockPos link = source.pos().immutable();
                if (!world.linkPositions().contains(link)) return "gauge_wire";
                var endpoint = new FactoryPanelPosition(link, PanelSlot.TOP_LEFT);
                var support = world.supportAt(link);
                if (support == null) return "gauge_wire";
                if (edit.kind() == Kind.UNLINK) {
                    if (panel.targetedByLinks.remove(link) == null) return "gauge_wire";
                    support.disconnect(panel);
                } else {
                    if (panel.targetedByLinks.containsKey(link) || panel.targetedByLinks.size() >= FactoryImporter.MAX_LINKS
                            || !compatible(world, pos, link, true)) return "gauge_wire";
                    panel.addConnection(endpoint);
                    if (!panel.targetedByLinks.containsKey(link) || !support.getLinkedPanels().contains(target))
                        return "gauge_wire";
                }
            }
            default -> throw new IllegalArgumentException("Unknown gauge edit");
        }
        return "";
    }

    private static void invalidateMonitor(FactoryPanelBehaviour panel) {
        panel.satisfied = panel.promisedSatisfied = false;
        panel.waitingForNetwork = true;
    }

    // Consult consumers, not a possibly incomplete reverse index. When the entire board goes away,
    // only consumers that will survive the operation need to be protected.
    static boolean usedInCraft(FactoryWorld world, BlockPos pos, PanelSlot slot) {
        for (var template : world.templates()) {
            if (slot == null && template.entity.getBlockPos().equals(pos)) continue;
            for (var inputs : template.inputs.values()) for (var from : inputs)
                if (from.pos().equals(pos) && (slot == null || from.slot() == slot)) return true;
        }
        for (var board : world.boards()) {
            if (slot == null && board.getBlockPos().equals(pos)) continue;
            for (var panel : board.panels.values()) {
                if (!panel.isActive() || panel.activeCraftingArrangement.isEmpty()) continue;
                for (var input : panel.targetedBy.keySet())
                    if (input.pos().equals(pos) && (slot == null || slot == input.slot())) return true;
            }
        }
        return false;
    }

    private static boolean inPlane(BlockPos pos, Direction face, BlockPos source) {
        return pos.closerThan(source, 16) && pos.get(face.getAxis()) == source.get(face.getAxis());
    }

    static boolean compatible(FactoryWorld world, BlockPos pos, BlockPos source, boolean wireless) {
        return compatible(world.getBlockState(pos), pos, world.getBlockState(source), source, wireless);
    }

    static boolean compatible(BlockState panel, BlockPos pos, BlockState other, BlockPos source, boolean wireless) {
        boolean template = Templates.block(panel);
        if (template ? wireless || !(other.getBlock() instanceof FactoryPanelBlock || Templates.block(other))
                : !(panel.getBlock() instanceof FactoryPanelBlock)) return false;
        Direction face = FactoryPanelBlock.connectedDirection(panel);
        if (!inPlane(pos, face, source)) return false;
        if (wireless) return other.getBlock() instanceof RedstoneLinkBlock && face == other.getValue(RedstoneLinkBlock.FACING);
        return (template || panel.getBlock() == other.getBlock()) && panel.getValue(FactoryPanelBlock.FACE) == other.getValue(FactoryPanelBlock.FACE)
                && panel.getValue(FactoryPanelBlock.FACING) == other.getValue(FactoryPanelBlock.FACING);
    }

    static BlockState orientPlacement(FactoryWorld world, BlockPos pos, BlockState state) {
        var neighbor = world.boards().stream().map(board -> board.getBlockPos())
                .filter(key -> !key.equals(pos) && inPlane(key, FactoryPanelBlock.connectedDirection(world.getBlockState(key)), pos))
                .min(Comparator.<BlockPos>comparingDouble(key -> key.distSqr(pos)).thenComparing(BlockPos::compareTo))
                .map(world::getBlockState);
        if (state.getBlock() instanceof RedstoneLinkBlock)
            return state.setValue(RedstoneLinkBlock.FACING, neighbor.map(FactoryPanelBlock::connectedDirection).orElse(Direction.UP));
        var mount = neighbor.orElse(state);
        return state.setValue(FactoryPanelBlock.FACE, mount.getValue(FactoryPanelBlock.FACE))
                .setValue(FactoryPanelBlock.FACING, mount.getValue(FactoryPanelBlock.FACING))
                .setValue(FactoryPanelBlock.POWERED, false).setValue(FactoryPanelBlock.WATERLOGGED, false);
    }

    private static ItemStack safeSample(ItemStack held, boolean channel, HolderLookup.Provider registries) {
        var checked = FilterSample.ghost(held, registries);
        if (!channel || checked.isEmpty()) return checked;
        // Frequency.of compares only the item and dye, not names or other filter details.
        var key = new ItemStack(checked.getItem());
        var dye = checked.get(DataComponents.DYED_COLOR);
        if (dye != null) key.set(DataComponents.DYED_COLOR, dye);
        return key;
    }
}
