package dev.factorycontroller;

import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBehaviour;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlockEntity;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock.PanelSlot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;

/** Shared device lifecycle. Optional implementation is never initialized on a plain Create installation. */
final class PanelDevices {
    private static final String SLOTS = "ControllerNativeV1";
    private record Installed(PanelCatalog catalog, Class<?> customBase) {}
    private static volatile Installed installed;
    static void install(PanelCatalog.Builder builder, Class<?> base) {
        installed = new Installed(builder.build(), base);
    }
    static boolean enabled() { return installed != null && installed.customBase != null; }
    static boolean selectable(ItemStack stack) {
        var state = installed;
        return state != null && state.catalog.accepts(stack);
    }
    static boolean savedSlot(CompoundTag board, PanelSlot slot) {
        return board.contains(SLOTS, Tag.TAG_COMPOUND) && board.getCompound(SLOTS).contains(slot.getSerializedName(), Tag.TAG_COMPOUND);
    }
    static boolean add(FactoryWorld world, FactoryPanelBlockEntity board, PanelSlot slot, ItemStack payment) {
        var state = installed;
        if (state == null || board == null || world.isClosed() || world.published() || world.running()
                || !world.owns(board.getBlockPos(), board)) return false;
        if (!state.catalog.add(board, slot, world.frequency(), payment)) return false;
        var placed = board.panels.get(slot);
        return !custom(placed) || NativeCorners.place(world, placed);
    }
    static boolean twin(FactoryPanelBehaviour panel) { return custom(panel) && NativeCorners.twin(panel); }
    static boolean custom(FactoryPanelBehaviour panel) { return enabled() && installed.customBase.isInstance(panel); }
    static boolean passive(FactoryPanelBehaviour panel) { return custom(panel) && NativeSlots.type(panel).path.equals("passive"); }
    static boolean ingredient(FactoryPanelBehaviour panel) {
        return panel != null && (!custom(panel) || passive(panel) || NativeSlots.type(panel).path.equals("filter"));
    }
    static boolean order(FactoryPanelBehaviour panel) { return panel != null && (!custom(panel) || passive(panel)); }
    static boolean contains(FactoryPanelBlockEntity board) {
        return enabled() && board != null && board.panels.values().stream().anyMatch(PanelDevices::custom);
    }
    static boolean accepts(FactoryWorld world, GaugeAction edit) {
        var panel = PanelSession.local(world, edit.target());
        return custom(panel) && NativeSlots.type(panel) == edit.intent().device();
    }
    static CompoundTag save(FactoryPanelBlockEntity board, HolderLookup.Provider registries) {
        var tag = new CompoundTag();
        tag.putBoolean("Restocker", board.restocker);
        AddonPanels.writeSlots(board, tag, registries);
        AddonPanels.written(board, tag);
        return tag.copy();
    }
    static void saveSlot(FactoryPanelBehaviour panel, CompoundTag board, HolderLookup.Provider registries) {
        var slots = board.getCompound(SLOTS);
        slots.put(panel.slot.getSerializedName(), NativeSlots.save(panel, registries));
        board.put(SLOTS, slots);
    }
    // Private saved-world format only. The schematic importer never calls this reader.
    static void restore(FactoryWorld world, net.minecraft.core.BlockPos pos, CompoundTag saved, HolderLookup.Provider registries) {
        boolean custom = saved.contains(SLOTS);
        var standard = custom ? saved.copy() : saved;
        if (custom) {
            if (!enabled() || !saved.contains(SLOTS, Tag.TAG_COMPOUND) || saved.getCompound(SLOTS).isEmpty()
                    || saved.getBoolean("Restocker")) throw new AddonPanels.Unsupported("addon_extra");
            standard.remove(SLOTS);
        }
        BoardData.validate(standard, registries);
        world.restoreBoard(pos, standard, registries);
        if (custom) NativeSlots.restore(world.boardAt(pos), saved.getCompound(SLOTS), registries, world.frequency());
    }
}
