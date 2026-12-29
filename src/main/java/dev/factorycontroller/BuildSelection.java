package dev.factorycontroller;

import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.AttachFace;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

/** Inventory indices, not menu slot ids. The slot witnesses the choice; it is not a payment source. */
record BuildSelection(Item item, int slot, int count) {
    static final BuildSelection EMPTY = new BuildSelection(Items.AIR, 0, 0);

    boolean empty() { return count == 0; }

    static boolean singleCell(BlockState state) {
        return !state.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF) && !state.hasProperty(BlockStateProperties.BED_PART);
    }

    static BlockState mount(BlockState state, Direction face) {
        state = state.setValue(FactoryPanelBlock.FACE, switch (face) {
            case UP -> AttachFace.FLOOR;
            case DOWN -> AttachFace.CEILING;
            default -> AttachFace.WALL;
        });
        return face.getAxis().isHorizontal() ? state.setValue(FactoryPanelBlock.FACING, face) : state;
    }

    // A tuning-only patch is not material. Never flatten a name, inventory or another BE's data.
    static boolean selectable(ItemStack stack) {
        if (stack.isEmpty() || !(stack.getItem() instanceof BlockItem block)) return false;
        var state = block.getBlock().defaultBlockState();
        if (state.isAir() || state.is(Blocks.STRUCTURE_VOID) || !singleCell(state)) return false;
        if (block.getBlock() instanceof FactoryPanelBlock) return PanelDevices.selectable(stack);
        if (stack.getComponentsPatch().isEmpty()) return true;
        return tunedGauge(stack);
    }

    static boolean tunedGauge(ItemStack stack) {
        if (stack.getComponentsPatch().size() != 1 || !(stack.getItem() instanceof BlockItem block)) return false;
        var state = block.getBlock().defaultBlockState();
        if (!(block.getBlock() instanceof FactoryPanelBlock) && !Templates.block(state)) return false;
        var data = stack.get(DataComponents.BLOCK_ENTITY_DATA);
        if (data == null) return false;
        var tag = data.copyTag();
        if (!tag.hasUUID("Freq")) return false;
        if (tag.size() == 1) return true;
        var id = block.getBlock() instanceof FactoryPanelBlock panel
                ? BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(panel.getBlockEntityType()) : Templates.ID;
        return tag.size() == 2 && id != null && id.toString().equals(tag.getString("id"));
    }

    static BuildSelection pick(Inventory inv, int slot) {
        if (slot < 0 || slot >= Inventory.INVENTORY_SIZE) return EMPTY;
        var stack = inv.getItem(slot);
        return selectable(stack) ? total(inv, stack, slot) : EMPTY;
    }

    BuildSelection refresh(Inventory inv) {
        return empty() ? EMPTY : total(inv, new ItemStack(item), slot);
    }

    private static BuildSelection total(Inventory inv, ItemStack sample, int preferred) {
        int first = -1, count = 0;
        for (int i = 0; i < Inventory.INVENTORY_SIZE; i++) {
            var candidate = inv.getItem(i);
            if (!candidate.is(sample.getItem()) || !selectable(candidate)) continue;
            if (first < 0 || i == preferred) first = i;
            count = Math.addExact(count, candidate.getCount());
        }
        return first < 0 ? EMPTY : new BuildSelection(sample.getItem(), first, count);
    }

    // Re-check the live slot even if the same item exists elsewhere. A stale packet cannot
    // turn a newly arrived stack into a different placement; the next client refresh rebinds.
    static BlockState resolve(Inventory inv, int slot, Item expected) {
        if (slot < 0 || slot >= Inventory.INVENTORY_SIZE) return null;
        var stack = inv.getItem(slot);
        if (stack.getItem() != expected || !selectable(stack)) return null;
        return ((BlockItem) stack.getItem()).getBlock().defaultBlockState();
    }
}
