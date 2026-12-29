package dev.factorycontroller;

import java.util.EnumMap;
import java.util.Map;
import java.util.Set;

import com.google.common.collect.MapMaker;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBehaviour;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock.PanelSlot;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlockEntity;
import com.simibubi.create.foundation.utility.CreateLang;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;

/** Server-only. Optional behaviours must never turn into an ordinary ordering panel by accident. */
final class AddonPanels {
    private AddonPanels() {}

    static final class Unsupported extends IllegalArgumentException {
        Unsupported(String key) { super(key); }
    }

    private static final String DEMAND = "CreateImpDemandMode", WIDTH = "extra_gauges$CraftWidth";
    private static final String RESOURCE = "CFLResourceGauge", PROXY = "fluidlogistics:fluid_proxy/";
    private static final Set<String> LEGACY = Set.of("FluidRestockThreshold", "FluidPromiseLimit",
            "FluidAdditionalStock", "FluidRemainingAdditionalStock");
    private static final Set<String> RESOURCE_INTS = Set.of("RestockThreshold", "PromiseLimit", "AdditionalStock",
            "LastStored", "LastPromised", "LastUnloadedLinks", "RemainingAdditionalStock", "RequestTimer");
    // Weak identity keys: never key by position, network or layout index. Values contain no BE/Level references.
    private static final Map<FactoryPanelBlockEntity, EnumMap<PanelSlot, CompoundTag>> retained =
            new MapMaker().weakKeys().makeMap();

    static void validateBoard(CompoundTag board) {
        // Deployer 1.4.0 creates different behaviour objects during BE.read, before Create reads the slots.
        if (board.contains("CustomPanels") && (!(board.get("CustomPanels") instanceof CompoundTag types) || !types.isEmpty()))
            throw new Unsupported("addon_extra");
        // These are slot fields, not board settings. Don't strip a malformed/misplaced type marker.
        if (board.contains(DEMAND)) throw new Unsupported("addon_improve");
        if (board.contains(WIDTH) || board.contains("TargetedByExtra")) throw new Unsupported("addon_extra");
        if (board.getAllKeys().stream().anyMatch(AddonPanels::fluidKey)) throw new Unsupported("addon_fluid");
    }

    private static boolean flag(CompoundTag tag, String key) {
        return tag.contains(key, Tag.TAG_BYTE) && (tag.getByte(key) == 0 || tag.getByte(key) == 1);
    }

    private static boolean fluidKey(String name) {
        return name.startsWith("CFL") || LEGACY.contains(name);
    }

    static boolean carrier(CompoundTag item) {
        return item.getString("id").startsWith(PROXY)
                || item.getCompound("components").contains("fluidlogistics:fluid_tank_content")
                || item.getCompound("components").contains("fluidlogistics:fluid_proxy_components");
    }

    static boolean bareProxy(CompoundTag item) {
        String id = item.getString("id");
        return id.startsWith(PROXY) && id.length() <= 256 && ResourceLocation.tryParse(id) != null
                && item.size() == 2 && item.contains("count", Tag.TAG_INT) && item.getInt("count") == 1;
    }

    private static void validateCommon(CompoundTag slot) {
        // Deployer writes an empty extra list even for Create's ordinary slots. EG omits width 3.
        if ((slot.contains("TargetedByExtra") && (!(slot.get("TargetedByExtra") instanceof ListTag extra) || !extra.isEmpty()))
                || (slot.contains(WIDTH) && !slot.contains(WIDTH, Tag.TAG_INT)) || slot.contains("CustomPanels"))
            throw new Unsupported("addon_extra");
        if (slot.contains(DEMAND) && !flag(slot, DEMAND)) throw new Unsupported("addon_improve");
        for (String key : slot.getAllKeys()) {
            if (key.startsWith("CreateImp") && !key.equals(DEMAND)) throw new Unsupported("addon_improve");
            if (key.startsWith("deployer$") || key.startsWith("extra_gauges$") && !key.equals(WIDTH))
                throw new Unsupported("addon_extra");
        }
        for (Tag cell : slot.getList("Craft", Tag.TAG_COMPOUND))
            if (carrier((CompoundTag) cell)) throw new Unsupported("addon_fluid");
    }

    /** Only this path handles external templates. No add-on item codec, request history or opaque tag. */
    static void importSlot(CompoundTag raw, CompoundTag clean) {
        validateCommon(raw);
        var filter = raw.getCompound("Filter");
        if (raw.getAllKeys().stream().anyMatch(AddonPanels::fluidKey) || carrier(filter)) {
            validateSaved(raw);
            // Create's writeSafe can preserve a proxy without the optional type marker.
            if (raw.contains("Filter") && !raw.contains("Filter", Tag.TAG_COMPOUND)
                    || (!filter.isEmpty() || !raw.contains("CFLGaugeType")) && !bareProxy(filter)
                    || raw.getBoolean(DEMAND) || raw.contains("CFLGaugeKind") || raw.getAllKeys().stream().anyMatch(LEGACY::contains))
                throw new Unsupported("addon_fluid");
            clean.putString("CFLGaugeType", FluidGauges.TYPE.toString());
            clean.put("Filter", filter.copy());
            var settings = raw.getCompound(RESOURCE);
            for (var key : Set.of("RestockThreshold", "PromiseLimit", "AdditionalStock")) {
                int value = settings.getInt(key);
                if (value < (key.equals("PromiseLimit") ? -1 : 0) || value > FluidSettings.MAX) throw new Unsupported("addon_fluid");
            }
            var config = new CompoundTag();
            for (var key : Set.of("RestockThreshold", "PromiseLimit", "AdditionalStock", "EnhancementsVisible"))
                if (settings.contains(key)) config.put(key, settings.get(key).copy());
            clean.put(RESOURCE, config);
        }
        if (raw.contains(WIDTH) && raw.getInt(WIDTH) != 3) {
            int width = raw.getInt(WIDTH);
            if (width < 4 || !ExtraGrid.available() || clean.contains("CFLGaugeType")
                    || !ExtraGrid.valid(raw.getList("Craft", Tag.TAG_COMPOUND).size(), width)) throw new Unsupported("addon_extra");
            clean.putInt(WIDTH, width);
        }
        if (raw.contains(DEMAND)) clean.putBoolean(DEMAND, raw.getBoolean(DEMAND));
    }

    /** Check typed scalars before either native restore or disk-only quarantine. */
    static void validateSaved(CompoundTag slot) {
        validateCommon(slot);
        CompoundTag filter = slot.getCompound("Filter");
        if (carrier(filter) && !bareProxy(filter)) throw new Unsupported("addon_fluid");
        for (String key : slot.getAllKeys()) {
            if (!fluidKey(key)) continue;
            boolean known = switch (key) {
                case "CFLGaugeType" -> "fluidlogistics:fluid".equals(slot.getString(key));
                case "CFLGaugeKind" -> "fluid".equals(slot.getString(key));
                case RESOURCE -> slot.get(key) instanceof CompoundTag settings && settings.getAllKeys().stream()
                        .allMatch(k -> RESOURCE_INTS.contains(k) && settings.contains(k, Tag.TAG_INT)
                                || k.equals("EnhancementsVisible") && flag(settings, k));
                default -> LEGACY.contains(key) && slot.contains(key, Tag.TAG_INT);
            };
            if (!known) throw new Unsupported("addon_fluid");
        }
    }

    private static boolean isolated(String key) { return key.equals(WIDTH) || fluidKey(key); }

    // FluidLogistics 1.3.3 can infer a resource *even without* CFLGaugeType from a legacy filter.
    static CompoundTag forRead(CompoundTag data) {
        validateBoard(data);
        CompoundTag result = data;
        for (PanelSlot slot : PanelSlot.values()) {
            String key = CreateLang.asId(slot.name());
            if (!data.contains(key)) continue;
            CompoundTag source = data.getCompound(key);
            if (FluidGauges.usable(source)) {
                if (source.contains(WIDTH)) {
                    if (result == data) result = data.copy();
                    result.getCompound(key).remove(WIDTH);
                }
                continue;
            }
            boolean proxy = bareProxy(source.getCompound("Filter"));
            if (!proxy && source.getAllKeys().stream().noneMatch(AddonPanels::isolated)) continue;
            if (result == data) result = data.copy();
            CompoundTag clean = result.getCompound(key);
            for (String field : source.getAllKeys()) if (isolated(field)) clean.remove(field);
            if (proxy) clean.put("Filter", new CompoundTag());
        }
        return result;
    }

    static void restored(FactoryPanelBlockEntity board, CompoundTag data) {
        var slots = new EnumMap<PanelSlot, CompoundTag>(PanelSlot.class);
        for (var slot : PanelSlot.values()) {
            var source = data.getCompound(CreateLang.asId(slot.name()));
            var state = new CompoundTag();
            if (source.contains(DEMAND)) state.putBoolean(DEMAND, source.getBoolean(DEMAND));
            if (FluidGauges.usable(source)) {
                if (source.contains(WIDTH)) state.putInt(WIDTH, source.getInt(WIDTH));
                var panel = board.panels.get(slot);
                var expected = source.getCompound("Filter");
                if (!panel.isActive() || !FluidGauges.fluid(panel) || expected.isEmpty() != panel.getFilter().isEmpty()
                        || !expected.isEmpty() && !expected.getString("id").equals(net.minecraft.core.registries.BuiltInRegistries.ITEM
                                .getKey(panel.getFilter().getItem()).toString())) throw FluidGauges.unsupported();
            } else {
                for (String field : source.getAllKeys())
                    if (isolated(field)) state.put(field, source.get(field).copy());
                if (bareProxy(source.getCompound("Filter"))) state.put("Filter", source.getCompound("Filter").copy());
                // Native read is deliberately shielded from raw optional fields. Reapply only a verified stride.
                int width = state.getInt(WIDTH);
                var panel = board.panels.get(slot);
                if (width > 3 && ExtraGrid.available() && panel.isActive() && !board.restocker && !state.contains("Filter")
                        && ExtraGrid.valid(panel.activeCraftingArrangement.size(), width)) ExtraGrid.set(panel, width);
            }
            if (!state.isEmpty()) slots.put(slot, state);
        }
        if (slots.isEmpty()) retained.remove(board);
        else retained.put(board, slots);
    }

    static void writeSlots(FactoryPanelBlockEntity board, CompoundTag data, HolderLookup.Provider registries) {
        var slots = retained.get(board);
        for (var panel : board.panels.values()) {
            if (PanelDevices.custom(panel)) { PanelDevices.saveSlot(panel, data, registries); continue; }
            var state = slots == null ? null : slots.get(panel.slot);
            if (state != null && state.getBoolean(DEMAND)) ImproveDemand.write(panel, data, registries);
            else panel.write(data, registries, false);
        }
    }

    static void written(FactoryPanelBlockEntity board, CompoundTag data) {
        // Improve.write clears its own boolean when the feature is disabled or inputs disappear.
        // Never let that erase a requested mode, even if the add-on was removed between server runs.
        var slots = retained.get(board);
        if (slots != null) slots.forEach((slot, state) -> {
            String key = CreateLang.asId(slot.name());
            if (data.contains(key, Tag.TAG_COMPOUND)) {
                var target = data.getCompound(key);
                for (String field : state.getAllKeys()) target.put(field, state.get(field).copy());
            }
        });
    }

    static int width(CompoundTag slot) { return slot.getInt(WIDTH); }

    static int width(FactoryPanelBehaviour panel) {
        var slots = retained.get(panel.panelBE());
        var state = slots == null ? null : slots.get(panel.slot);
        return state != null && width(state) > 3 ? width(state) : 0;
    }

    static void resetWidth(FactoryPanelBehaviour panel) {
        var slots = retained.get(panel.panelBE());
        var state = slots == null ? null : slots.get(panel.slot);
        if (state == null || !state.contains(WIDTH)) return;
        if (width(state) > 3) ExtraGrid.set(panel, 3);
        state.remove(WIDTH);
        if (state.isEmpty()) slots.remove(panel.slot);
        if (slots.isEmpty()) retained.remove(panel.panelBE());
    }

    static boolean demand(FactoryPanelBehaviour panel) {
        var slots = retained.get(panel.panelBE());
        var state = slots == null ? null : slots.get(panel.slot);
        return state != null && state.getBoolean(DEMAND);
    }

    static boolean setDemand(FactoryPanelBehaviour panel, boolean enabled) {
        if (enabled && (panel.panelBE().restocker || panel.targetedBy.isEmpty() || FluidGauges.fluid(panel))) return false;
        if (enabled == demand(panel)) return true;
        if (!ImproveDemand.set(panel, enabled) || enabled && !ImproveDemand.ready(panel)) return false;
        var slots = retained.computeIfAbsent(panel.panelBE(), unused -> new EnumMap<>(PanelSlot.class));
        slots.computeIfAbsent(panel.slot, unused -> new CompoundTag()).putBoolean(DEMAND, enabled);
        return true;
    }

    static void moved(FactoryPanelBlockEntity before, PanelSlot from, FactoryPanelBlockEntity after, PanelSlot to) {
        var old = retained.get(before);
        var data = old == null ? null : old.remove(from);
        var next = retained.get(after);
        if (next != null) next.remove(to);
        if (data != null) retained.computeIfAbsent(after, ignored -> new EnumMap<>(PanelSlot.class)).put(to, data);
    }

    static void removed(FactoryPanelBlockEntity board, PanelSlot slot) {
        resetWidth(board.panels.get(slot));
        FluidGauges.clear(board.panels.get(slot));
        var slots = retained.get(board);
        if (slots != null) {
            var previous = slots.remove(slot);
            if (previous != null && previous.getBoolean(DEMAND)) ImproveDemand.clear(board.panels.get(slot));
            if (slots.isEmpty()) retained.remove(board);
        }
    }

    static boolean canPublish(FactoryWorld world) {
        try {
            for (var board : world.boards()) check(board);
            return true;
        } catch (Unsupported rejected) { return false; }
    }

    /** Called for the entire layout before any native ticker, not just before the affected board. */
    static void check(FactoryPanelBlockEntity board) {
        var slots = retained.get(board);
        for (var panel : board.panels.values()) {
            CompoundTag state = slots == null ? null : slots.get(panel.slot);
            if (state != null) {
                for (String field : state.getAllKeys())
                    if (!field.equals(WIDTH) && !field.equals(DEMAND)) throw new Unsupported("addon_fluid");
                if (state.contains(WIDTH) && width(state) != 3 && (width(state) < 4 || !panel.isActive() || board.restocker
                        || FluidGauges.fluid(panel) || !ExtraGrid.valid(panel.activeCraftingArrangement.size(), width(state))
                        || !ExtraGrid.matches(panel, width(state)))) throw new Unsupported("addon_extra");
                if (state.getBoolean(DEMAND) && (!panel.isActive() || board.restocker || panel.targetedBy.isEmpty()
                        || !ImproveDemand.ready(panel))) throw new Unsupported("addon_improve");
            }
            if (panel.getClass() == FactoryPanelBehaviour.class) continue;
            if (PanelDevices.custom(panel)) { NativeSlots.check(panel); continue; }
            if (!FluidGauges.extension(panel)) throw new Unsupported("addon_extra");
            if (FluidGauges.fluid(panel)
                    && (!panel.isActive() || !panel.getFilter().isEmpty() && !FluidGauges.proxy(panel.getFilter())))
                throw FluidGauges.unsupported();
        }
    }
}
