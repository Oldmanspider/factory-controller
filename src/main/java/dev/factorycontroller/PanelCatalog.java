package dev.factorycontroller;

import java.util.IdentityHashMap;
import java.util.Map;
import java.util.UUID;

import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBehaviour;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock.PanelSlot;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlockEntity;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlockItem;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

/** Server and client use the same local, immutable admission policy. No factories run during discovery. */
final class PanelCatalog {
    static final String STANDARD = "standard_factory_panel_v1";
    private static final Mount STOCK = PanelCatalog::stock;

    interface Mount {
        boolean add(FactoryPanelBlockEntity board, PanelSlot slot, UUID network, ItemStack payment);
    }

    private static boolean ordinary(FactoryPanelBehaviour panel) {
        return panel.getClass() == FactoryPanelBehaviour.class || FluidGauges.extension(panel) && !FluidGauges.fluid(panel);
    }

    private static boolean stock(FactoryPanelBlockEntity board, PanelSlot slot, UUID network, ItemStack ignored) {
        if (!ordinary(board.panels.get(slot)) || !board.addPanel(slot, network)) return false;
        var panel = board.panels.get(slot);
        // FluidLogistics can replace a normal slot with its untyped wrapper.
        return ordinary(panel) && panel.isActive() && panel.blockEntity == board && panel.slot == slot;
    }

    static final class Builder {
        private final Map<Item, Entry> mounts = new IdentityHashMap<>();

        Builder() {
            // The primary BlockItem, not every other item pointing at this host block. Resource
            // gauges subclass FactoryPanelBlockItem and must never inherit the stock route.
            for (var block : BuiltInRegistries.BLOCK) {
                if (!(block instanceof FactoryPanelBlock)) continue;
                var item = block.asItem();
                if (item instanceof BlockItem bi && bi.getBlock() == block
                        && (item.getClass() == FactoryPanelBlockItem.class || item.getClass() == BlockItem.class))
                    bind(item, STOCK, true);
            }
        }

        // A mod can opt its own cosmetic item subclass into ordinary Create semantics. Never
        // accept a caller's factory, alias on a shared block, arbitrary NBT, or a replacement.
        boolean declare(String sender, Object message) {
            if (!(message instanceof ResourceLocation id) || !id.getNamespace().equals(sender)) return false;
            var item = BuiltInRegistries.ITEM.getOptional(id).orElse(null);
            if (!(item instanceof FactoryPanelBlockItem bi) || !(bi.getBlock() instanceof FactoryPanelBlock block)
                    || block.asItem() != item || !BuiltInRegistries.BLOCK.getKey(block).getNamespace().equals(sender)
                    || FluidGauges.registered(item)) return false;
            if (!mounts.containsKey(item)) bind(item, STOCK, true);
            return mounts.get(item).mount == STOCK;
        }

        void bind(Item item, Mount mount, boolean tuning) {
            if (item == null || item == Items.AIR || mount == null
                    || BuiltInRegistries.ITEM.getOptional(BuiltInRegistries.ITEM.getKey(item)).orElse(null) != item
                    || mounts.putIfAbsent(item, new Entry(mount, tuning)) != null)
                throw new IllegalStateException("Invalid or duplicate panel registration: " + item);
        }

        PanelCatalog build() { return new PanelCatalog(mounts); }
    }

    private record Entry(Mount mount, boolean tuning) {
        boolean accepts(ItemStack stack) {
            return stack.getComponentsPatch().isEmpty() || tuning && BuildSelection.tunedGauge(stack);
        }
    }
    private final Map<Item, Entry> mounts;
    private PanelCatalog(Map<Item, Entry> mounts) { this.mounts = new IdentityHashMap<>(mounts); }
    boolean accepts(ItemStack stack) {
        var entry = mounts.get(stack.getItem());
        return entry != null && entry.accepts(stack);
    }

    boolean add(FactoryPanelBlockEntity board, PanelSlot slot, UUID network, ItemStack payment) {
        if (board.isRemoved() || board.panels.get(slot) == null || board.panels.get(slot).isActive()) return false;
        // Empty is the internal default-slot operation (no client-selected item). MaterialExchange
        // still prices the actual board. A supplied but unknown item is never an implicit default.
        if (payment.isEmpty()) {
            var item = board.getBlockState().getBlock().asItem();
            var entry = mounts.get(item);
            return (item == Items.AIR || entry != null && entry.mount == STOCK) && stock(board, slot, network, payment);
        }
        var entry = mounts.get(payment.getItem());
        if (entry == null || !entry.accepts(payment)
                || payment.getItem() instanceof BlockItem bi && !board.getBlockState().is(bi.getBlock())) return false;
        return entry.mount.add(board, slot, network, payment);
    }
}
