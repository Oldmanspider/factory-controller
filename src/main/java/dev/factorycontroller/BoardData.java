package dev.factorycontroller;

import java.util.HashSet;
import java.util.List;

import com.mojang.serialization.DynamicOps;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock.PanelSlot;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelConnection;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition;
import com.simibubi.create.foundation.utility.CreateLang;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.world.item.ItemStack;

/** Preflight complete disk snapshots only. Create's normal readers accept partial results and empty fallbacks. */
final class BoardData {
    static void validate(CompoundTag data, HolderLookup.Provider registries) {
        AddonPanels.validateBoard(data);
        flag(data, "Restocker");
        var ops = registries.createSerializationContext(NbtOps.INSTANCE);
        int fields = 1;
        for (PanelSlot slot : PanelSlot.values()) {
            String key = CreateLang.asId(slot.name());
            if (!data.contains(key)) continue; // Inactive slots are absent, not empty compounds.
            fields++;
            CompoundTag panel = data.getCompound(key);
            AddonPanels.validateSaved(panel);
            for (String field : List.of("FilterAmount", "RecipeOutput", "PromiseClearingInterval", "Timer",
                    "LastLevel", "LastPromised", "LastUnloadedLinks")) require(panel.contains(field, Tag.TAG_INT));
            for (String field : List.of("UpTo", "Satisfied", "PromisedSatisfied", "Waiting", "RedstonePowered"))
                flag(panel, field);
            require(panel.contains("RecipeAddress", Tag.TAG_STRING) && panel.hasUUID("Freq"));
            // A plain legacy proxy may be absent from the item registry. It is never decoded or ticked.
            if (!AddonPanels.bareProxy(panel.getCompound("Filter"))) item(panel.get("Filter"), ops);
            for (Tag cell : list(panel, "Craft")) item(cell, ops);

            var outputs = new HashSet<FactoryPanelPosition>();
            for (Tag target : list(panel, "Targeting"))
                require(outputs.add(FactoryPanelPosition.CODEC.parse(ops, target).getOrThrow(IllegalArgumentException::new)));
            inputs(list(panel, "TargetedBy"), false);
            inputs(list(panel, "TargetedByLinks"), true);
            require(panel.contains("Promises") == data.getBoolean("Restocker"));
            if (data.getBoolean("Restocker")) {
                for (Tag value : list(panel.getCompound("Promises"), "List")) {
                    CompoundTag promise = (CompoundTag) value;
                    CompoundTag stack = promise.getCompound("promised_stack");
                    require(promise.contains("ticks_existed", Tag.TAG_INT)
                            && stack.contains("count", Tag.TAG_INT) && stack.getInt("count") >= 0);
                    item(stack.get("item_stack"), ops);
                }
            }
        }
        require(data.size() == fields); // An unknown slot name would be discarded on the next save.
    }

    static void item(Tag value, DynamicOps<Tag> ops) {
        if (!(value instanceof CompoundTag item)) throw new IllegalArgumentException("Invalid factory item");
        if (item.isEmpty()) return; // ItemStack.saveOptional
        // Check the constituent codecs, not a second ItemStack constructor (verifyComponentsAfterLoad).
        // Vanilla's count codec silently substitutes 1 for invalid data.
        require(item.contains("id", Tag.TAG_STRING) && ItemStack.ITEM_NON_AIR_CODEC.parse(ops, item.get("id")).isSuccess());
        require(item.contains("count", Tag.TAG_INT) && item.getInt("count") > 0 && item.getInt("count") <= 99);
        if (item.contains("components")) require(DataComponentPatch.CODEC.parse(ops, item.get("components")).isSuccess());
    }

    // Shared by disk preflight and schematic import. The actual codec is extended by Deployer.
    static FactoryPanelConnection connection(CompoundTag entry, boolean wireless) {
        String expected = wireless ? "deployer:redstone" : "deployer:stock_connection";
        return connection(entry, expected);
    }

    static FactoryPanelConnection connection(CompoundTag entry, String expected) {
        if (entry.contains("deployer$id") && !expected.equals(entry.getString("deployer$id")))
            throw new AddonPanels.Unsupported("addon_extra");
        for (String key : entry.getAllKeys())
            if (key.startsWith("deployer$") && !key.equals("deployer$id") && !key.equals("deployer$path"))
                throw new AddonPanels.Unsupported("addon_extra");
        boolean drawn = entry.contains("deployer$path");
        String path = entry.getString("deployer$path");
        if (drawn && (path.isEmpty() || path.length() > 256)) throw new AddonPanels.Unsupported("addon_extra");
        require(entry.contains("amount", Tag.TAG_INT) && entry.contains("arrow_bending", Tag.TAG_INT));
        var edge = FactoryPanelConnection.CODEC.parse(NbtOps.INSTANCE, entry).getOrThrow(IllegalArgumentException::new);
        if (drawn) {
            // Deployer 1.4.0 discards malformed optional fields. Vanilla also ignores unknown fields.
            // Don't silently lose the path in either case. Only drawn edges pay for a second pass.
            var encoded = FactoryPanelConnection.CODEC.encodeStart(NbtOps.INSTANCE, edge).result().orElse(null);
            if (!(encoded instanceof CompoundTag tag) || !path.equals(tag.getString("deployer$path"))
                    || entry.contains("deployer$id") && !expected.equals(tag.getString("deployer$id")))
                throw new AddonPanels.Unsupported("addon_extra");
        }
        return edge;
    }

    private static void inputs(ListTag entries, boolean wireless) {
        var seen = new HashSet<>();
        for (Tag value : entries) {
            var edge = connection((CompoundTag) value, wireless);
            // Native maps key wireless connections by block alone; a duplicate would silently replace an input.
            require(seen.add(wireless ? edge.from.pos() : edge.from));
        }
    }

    private static ListTag list(CompoundTag parent, String key) {
        if (parent.get(key) instanceof ListTag list && (list.isEmpty() || list.getElementType() == Tag.TAG_COMPOUND))
            return list;
        throw new IllegalArgumentException("Invalid factory panel list: " + key);
    }

    private static void flag(CompoundTag tag, String key) {
        require(tag.contains(key, Tag.TAG_BYTE) && (tag.getByte(key) == 0 || tag.getByte(key) == 1));
    }

    private static void require(boolean valid) {
        if (!valid) throw new IllegalArgumentException("Malformed saved factory panel");
    }
}
