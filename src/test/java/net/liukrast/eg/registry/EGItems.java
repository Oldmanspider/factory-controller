package net.liukrast.eg.registry;

import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Item;
import net.neoforged.neoforge.registries.DeferredItem;

/** Only used by BasicPanelScreen's item-based window title. */
public final class EGItems {
    public static final DeferredItem<Item> COUNTER_GAUGE = DeferredItem.createItem(ResourceLocation.parse("minecraft:clock"));
    public static final DeferredItem<Item> LOGIC_GAUGE = DeferredItem.createItem(ResourceLocation.parse("minecraft:comparator"));
    public static final DeferredItem<Item> INT_GAUGE = LOGIC_GAUGE;
    public static final DeferredItem<Item> NIXIE_GAUGE = LOGIC_GAUGE;
    public static final DeferredItem<Item> CORNER_GAUGE = LOGIC_GAUGE;
    public static final DeferredItem<Item> PULSE_GAUGE = DeferredItem.createItem(ResourceLocation.parse("minecraft:lever"));
    public static final DeferredItem<Item> LED_GAUGE = DeferredItem.createItem(ResourceLocation.parse("minecraft:redstone_lamp"));
}
