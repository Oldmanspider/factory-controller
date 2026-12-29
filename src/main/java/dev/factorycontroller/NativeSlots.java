package dev.factorycontroller;

import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBehaviour;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock.PanelSlot;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlockEntity;
import net.liukrast.deployer.lib.logistics.board.AbstractPanelBehaviour;
import net.liukrast.deployer.lib.logistics.board.ScrollPanelBehaviour;
import net.liukrast.eg.content.logistics.board.CounterPanelBehaviour;
import net.liukrast.eg.content.logistics.board.LogicPanelBehaviour;
import net.liukrast.eg.content.logistics.board.led.LedPanelBehaviour;
import net.liukrast.eg.content.logistics.board.pulse.PulsePanelBehaviour;
import net.minecraft.world.item.ItemStack;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;

/** Runs only with reviewed Deployer and EG versions. Mount through the original registered factories. */
final class NativeSlots {
    static void register(PanelCatalog.Builder builder) {
        NativeBindings.verifyRegistry();
        NativeBindings.bind(builder);
        PanelDevices.install(builder, AbstractPanelBehaviour.class);
    }
    static boolean place(FactoryPanelBlockEntity board, PanelSlot slot, UUID frequency, NativeFrame.Type type, ItemStack payment) {
        if (!(board.getLevel() instanceof FactoryLevel level) || level.getBlockEntity(board.getBlockPos()) != board
                || board.restocker || board.panels.get(slot).isActive() || !payment.getComponentsPatch().isEmpty()) return false;
        // PanelBlockItem.applyToSlot would play a placement sound even on a discarded transaction.
        // Use its registered PanelType factory and the same late-attach API, without physical feedback.
        var panel = create(board, slot, type);
        if (!payment.is(panel.getItem())) return false;
        panel.network = frequency;
        panel.active = true;
        attach(board, panel);
        return true;
    }

    static String remove(FactoryWorld world, FactoryPanelBehaviour panel) {
        if (world.published() || world.running() || PanelSession.local(world, panel.getPanelPosition()) != panel) return "changed";
        check(panel);
        if (!panel.targetedBy.isEmpty() || !panel.targeting.isEmpty()) return "gauge_wire";
        var pair = NativeCorners.pair(panel);
        if (pair != null) {
            if (!NativeCorners.valid(world, panel)) return "changed";
            var peer = PanelSession.local(world, pair);
            if (!peer.targetedBy.isEmpty() || !peer.targeting.isEmpty()) return "gauge_wire";
            if (!detach(world, peer).isEmpty()) return "changed";
        }
        return detach(world, panel);
    }
    private static String detach(FactoryWorld world, FactoryPanelBehaviour panel) {
        var board = panel.panelBE();
        // Do not call destroy / drop. Only the old paid slot receipt may produce an item.
        var empty = new FactoryPanelBehaviour(board, panel.slot);
        empty.setNetwork(world.frequency());
        board.attachBehaviourLate(empty);
        board.panels.put(panel.slot, empty);
        board.lastShape = null;
        board.redraw = true;
        if (board.activePanels() == 0) {
            world.materials.forget(board.getBlockPos());
            if (!world.removeBlock(board.getBlockPos())) return "changed";
        }
        return "";
    }
    static NativeFrame.Type type(FactoryPanelBehaviour panel) {
        if (panel instanceof AbstractPanelBehaviour nativePanel) return NativeBindings.resolve(nativePanel);
        throw new AddonPanels.Unsupported("addon_extra");
    }
    static String destination(FactoryPanelBehaviour panel) {
        return ((net.liukrast.eg.content.logistics.board.OverflowPanelBehaviour)panel).getText();
    }
    static String sample(FactoryWorld world, FactoryPanelBehaviour panel, ItemStack sample, boolean initial) {
        var type = type(panel);
        if (!type.stock() || initial && capture(panel).projection().selected() || !panel.activeCraftingArrangement.isEmpty()
                || sample.isEmpty() && (!panel.targeting.isEmpty() || !panel.targetedBy.isEmpty())
                || GaugeEditor.usedInCraft(world, panel.getPos(), panel.slot)) return "changed";
        if (panel instanceof net.liukrast.eg.content.logistics.board.OverflowPanelBehaviour overflow) {
            if (sample.getItem() instanceof com.simibubi.create.content.logistics.filter.FilterItem) return "gauge_sample";
            overflow.setItem(sample);
        } else if (panel instanceof net.liukrast.eg.content.logistics.board.FilterPanelBehaviour filter) {
            // This is a ghost predicate, never a refundable inventory entry. Do not call eject() or destroy().
            if (!filter.setFilter(sample)) return "gauge_sample";
            var state = new CompoundTag();
            filter.easyWrite(state, panel.getWorld().registryAccess(), false);
            state.put("Filter", new CompoundTag());
            filter.easyRead(state, panel.getWorld().registryAccess(), false);
        } else if (!panel.setFilter(sample)) return "gauge_sample";
        return "";
    }
    private static void require(boolean valid) {
        if (!valid) throw new IllegalArgumentException("Inconsistent native slot");
    }
    static int output(FactoryPanelBehaviour panel) {
        if (panel instanceof AbstractPanelBehaviour nativePanel && type(panel).extended()) return nativePanel.isBulbLit() ? 1 : 0;
        if (panel instanceof CounterPanelBehaviour) return panel.count;
        if (panel instanceof LogicPanelBehaviour gate) return gate.isBulbLit() ? 1 : 0;
        return panel instanceof PulsePanelBehaviour pulse ? (pulse.isOn() ? 1 : 0) : ((LedPanelBehaviour)panel).getColor();
    }
    static NativeFrame capture(FactoryPanelBehaviour panel) {
        var type = type(panel);
        if (type.extended()) {
            var p = (AbstractPanelBehaviour)panel;
            var tag = new CompoundTag();
            p.easyWrite(tag, p.getWorld().registryAccess(), true);
            if (type.path.equals("comparator")) tag.putBoolean("GatePowered", p.redstonePowered);
            var view = PanelProjection.from(type, tag);
            return new NativeFrame(type, p.getCustomName(), view.mode(), 0, 0, 0, List.of(), output(panel), view);
        }
        if (panel instanceof ScrollPanelBehaviour scroll)
            return new NativeFrame(type, scroll.getCustomName(), scroll.getValue(), 0, 0, 0, List.of(), output(scroll));
        if (panel instanceof PulsePanelBehaviour p)
            return new NativeFrame(type, p.getCustomName(), p.getMode().ordinal(), p.getOnTicks(), p.getOffTicks(),
                    p.getRepeats(), List.of(), output(p));
        var led = (LedPanelBehaviour) panel;
        return new NativeFrame(type, led.getCustomName(), led.getMode().ordinal(), led.getOnColor(), led.getOffColor(),
                0, Arrays.stream(led.getStates()).boxed().toList(), output(led));
    }
    static void check(FactoryPanelBehaviour panel) {
        var type = type(panel);
        if (!panel.isActive() || panel.panelBE().restocker || !panel.activeCraftingArrangement.isEmpty()
                || !type.stock() && !panel.getFilter().isEmpty() || !panel.targetedByLinks.isEmpty()
                || panel.targetedBy.size() > 9 || panel instanceof PulsePanelBehaviour && !panel.targetedBy.isEmpty()
                || panel instanceof LedPanelBehaviour && !panel.targeting.isEmpty()) throw new AddonPanels.Unsupported("addon_extra");
    }
    private static AbstractPanelBehaviour create(FactoryPanelBlockEntity board, PanelSlot slot, NativeFrame.Type type) {
        require(!board.isRemoved() && (board.getLevel() instanceof FactoryLevel || board.getLevel() instanceof ClientFactoryLevel));
        var fresh = NativeBindings.factory(type).create(board, slot);
        require(type(fresh) == type && fresh.blockEntity == board && fresh.slot == slot);
        return fresh;
    }
    private static void attach(FactoryPanelBlockEntity board, AbstractPanelBehaviour panel) {
        var slot = panel.slot;
        board.panels.put(slot, panel);
        board.attachBehaviourLate(panel);
        require(board.getBehaviour(FactoryPanelBehaviour.getTypeForSlot(slot)) == panel);
        board.lastShape = null;
        board.redraw = true;
    }
    static CompoundTag save(FactoryPanelBehaviour panel, HolderLookup.Provider registries) {
        check(panel);
        var tag = new CompoundTag();
        var p = (AbstractPanelBehaviour) panel;
        tag.putString("Type", type(p).name());
        tag.putString("Name", p.getCustomName());
        p.easyWrite(tag, registries, false);
        // Logic inherits scroll-only easyWrite; the usual outer board tag is absent here.
        if (p instanceof LogicPanelBehaviour || type(p).path.equals("comparator")) tag.putBoolean("GatePowered", p.redstonePowered);
        NativeSignals.write(panel, tag);
        return tag;
    }
    static void restore(FactoryPanelBlockEntity board, CompoundTag slots, HolderLookup.Provider registries, UUID frequency) {
        require(board.getLevel() instanceof FactoryLevel && slots.size() <= PanelSlot.values().length);
        int loaded = 0;
        for (var slot : PanelSlot.values()) {
            String key = slot.getSerializedName();
            if (!slots.contains(key)) continue;
            require(!board.panels.get(slot).isActive() && slots.contains(key, Tag.TAG_COMPOUND));
            var raw = slots.getCompound(key);
            var type = NativeFrame.Type.valueOf(raw.getString("Type"));
            require(NativeFrame.validName(raw.getString("Name")) && raw.getIntArray("States").length <= 8
                    && raw.getLongArray("Pending").length <= 4096 && Float.isFinite(raw.getFloat("Input"))
                    && raw.getInt("Remaining") >= 0 && raw.getInt("Remaining") <= 999);
            var p = create(board, slot, type);
            // AbstractPanelBehaviour.setNetwork is deliberately a no-op. Its inherited UUID is
            // a local ownership stamp here; never register a signal panel on the real stock network.
            p.network = frequency;
            p.active = true;
            p.setCustomName(raw.getString("Name"));
            if (type.extended()) PanelProjection.from(type, raw);
            if (raw.contains("Freq")) require(raw.hasUUID("Freq") && frequency.equals(raw.getUUID("Freq")));
            p.easyRead(raw.copy(), registries, false);
            if (p instanceof LogicPanelBehaviour || type.path.equals("comparator")) p.redstonePowered = raw.getBoolean("GatePowered");
            if (type.path.equals("passive")) restoreOrder(p, raw);
            if (p instanceof CounterPanelBehaviour) require(!raw.getBoolean("Reset")); // no RESET port exposed
            NativeSignals.read(p, raw);
            capture(p); // Enforce the same bounds as the public projection before attaching.
            var encoded = save(p, registries);
            if (raw.contains("SignalInputs")) {
                var original = raw.getList("SignalInputs", Tag.TAG_COMPOUND);
                var written = encoded.getList("SignalInputs", Tag.TAG_COMPOUND);
                require(original.size() == written.size() && written.containsAll(original)); // unordered native input map
                encoded.put("SignalInputs", original);
            }
            require(raw.equals(encoded)); // reject ignored keys, silent clamps and malformed defaults
            attach(board, p);
            loaded++;
        }
        require(loaded == slots.size());
    }
    static void mirror(FactoryPanelBlockEntity board, PanelSlot slot, NativeFrame frame, HolderLookup.Provider registries) {
        require(board.getLevel() instanceof ClientFactoryLevel && !board.restocker);
        var panel = create(board, slot, frame.type());
        var fields = new CompoundTag();
        if (frame.projection() != null) {
            fields = frame.projection().fields();
            panel.network = new UUID(0, 0);
        } else if (frame.type().scroll()) {
            fields.putInt("ScrollValue", frame.mode());
            if (frame.type() == NativeFrame.Type.COUNTER) fields.putInt("Count", frame.output());
        } else if (frame.type() == NativeFrame.Type.PULSE) {
            fields.putInt("Mode", frame.mode());
            fields.putInt("OnTicks", frame.on()); fields.putInt("OffTicks", frame.off());
            fields.putInt("Repeats", frame.repeats()); fields.putBoolean("Output", frame.output() != 0);
        } else {
            fields.putInt("Mode", frame.mode());
            fields.putInt("OnColor", frame.on()); fields.putInt("OffColor", frame.off());
            fields.putIntArray("States", frame.colors()); fields.putInt("Color", frame.output());
        }
        panel.easyRead(fields, registries, true);
        if (frame.type().path.equals("passive")) restoreOrder(panel, fields);
        if (frame.type().path.equals("comparator")) panel.redstonePowered = fields.getBoolean("GatePowered");
        if (panel instanceof net.liukrast.eg.content.logistics.board.DialPanelBehaviour dial)
            dial.needle.setValue(dial.getFraction());
        if (panel instanceof LogicPanelBehaviour) panel.redstonePowered = frame.output() == 0;
        panel.bulb.setValue(panel.isBulbLit() ? 1 : 0);
        panel.setCustomName(frame.name());
        panel.active = true;
        require(frame.equals(capture(panel)));
        attach(board, panel);
    }

    // OrderingPanelBehaviour.easyRead assumes the outer Create tag has read the shared fields.
    private static void restoreOrder(AbstractPanelBehaviour panel, CompoundTag tag) {
        panel.satisfied = tag.getBoolean("Satisfied");
        panel.promisedSatisfied = tag.getBoolean("PromisedSatisfied");
        panel.recipeAddress = tag.getString("RecipeAddress");
        panel.recipeOutput = tag.getInt("RecipeOutput");
        panel.promiseClearingInterval = tag.getInt("PromiseClearingInterval");
    }
}
