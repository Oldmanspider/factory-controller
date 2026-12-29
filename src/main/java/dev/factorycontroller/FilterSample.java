package dev.factorycontroller;

import com.simibubi.create.content.logistics.filter.FilterItem;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.world.item.ItemStack;

/** A ghost ingredient is data, not inventory. Let the registered component codecs decide what it means. */
final class FilterSample {
    private FilterSample() {}
    static final int MAX_BYTES = 4096;

    static ItemStack decode(CompoundTag data, HolderLookup.Provider registries) {
        return decode(data, registries, false);
    }

    private static ItemStack decode(CompoundTag data, HolderLookup.Provider registries, boolean filterCard) {
        if (data.isEmpty()) return ItemStack.EMPTY;
        if (data.sizeInBytes() > MAX_BYTES || AddonPanels.carrier(data)
                || data.contains("components") && !data.contains("components", Tag.TAG_COMPOUND))
            throw new IllegalArgumentException("Invalid ghost sample");
        var ops = registries.createSerializationContext(NbtOps.INSTANCE);
        var stack = ItemStack.STRICT_CODEC.parse(ops, data).getOrThrow(IllegalArgumentException::new);
        if (stack.isEmpty() || (stack.getItem() instanceof FilterItem) != filterCard || stack.getCount() != data.getInt("count") && data.contains("count"))
            throw new IllegalArgumentException("Invalid filter");
        var saved = (CompoundTag) ItemStack.STRICT_CODEC.encodeStart(ops, stack).getOrThrow(IllegalArgumentException::new);
        if (saved.sizeInBytes() > MAX_BYTES || !saved.getCompound("components").equals(data.getCompound("components")))
            throw new IllegalArgumentException("Lossy component conversion");
        return stack;
    }

    static ItemStack ghost(ItemStack held, HolderLookup.Provider registries) {
        return ghost(held, registries, false);
    }

    static ItemStack ghost(ItemStack held, HolderLookup.Provider registries, boolean filterCard) {
        try {
            var one = held.copyWithCount(1);
            var checked = decode((CompoundTag) one.save(registries), registries, filterCard);
            return ItemStack.matches(one, checked) ? checked : ItemStack.EMPTY;
        } catch (RuntimeException invalid) { return ItemStack.EMPTY; }
    }
}
