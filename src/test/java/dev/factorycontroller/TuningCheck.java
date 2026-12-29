package dev.factorycontroller;

import java.util.Set;
import java.util.UUID;

import com.simibubi.create.content.logistics.packagerLink.LogisticallyLinkedBlockItem;
import net.minecraft.core.BlockPos;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;

final class TuningCheck {
    @SuppressWarnings("deprecation")
    static void run(RegistryAccess registries) {
        ((MappedRegistry<?>) BuiltInRegistries.BLOCK).unfreeze();
        var block = new FactoryControllerBlock(Block.Properties.of());
        Registry.register(BuiltInRegistries.BLOCK, "factory_controller:factory_controller", block);
        BuiltInRegistries.BLOCK.freeze();
        assert block.getTicker(null, block.defaultBlockState(), block.getBlockEntityType()) == null;

        var controller = new FactoryControllerBlockEntity(BlockPos.ZERO, Blocks.BARREL.defaultBlockState());
        UUID network = UUID.randomUUID();
        var legacy = new CompoundTag();
        legacy.putUUID("Freq", network);
        var rows = new ListTag();
        var row = new CompoundTag();
        row.putString("Name", "Legacy layout");
        rows.add(row);
        legacy.put("FactoryLayouts", rows);
        controller.read(legacy, registries, false);
        assert controller.saveCustomOnly(registries).contains("FactoryLayouts");

        // Ctrl + pick-block must strip even a pending migration, without consuming it.
        var picked = new ItemStack(Items.BARREL);
        controller.saveToItem(picked, registries);
        checkTuning(picked, network);
        assert controller.saveCustomOnly(registries).contains("FactoryLayouts");

        // Mining rolls loot after removal, retaining the original BE in the loot context.
        controller.destroy();
        controller.setRemoved();
        assert controller.isRemoved();
        var drop = new ItemStack(Items.BARREL);
        FactoryControllerBlock.copyFrequency(drop, controller);
        checkTuning(drop, network);
        System.out.println("PASS: no controller ticker, frequency-only Ctrl-pick and post-removal tuning");
    }

    private static void checkTuning(ItemStack stack, UUID network) {
        assert network.equals(LogisticallyLinkedBlockItem.networkFromStack(stack));
        assert stack.getComponentsPatch().size() == 1;
        var tag = stack.get(DataComponents.BLOCK_ENTITY_DATA).copyTag();
        assert tag.getAllKeys().equals(Set.of("id", "Freq")) : tag;
        assert tag.getString("id").equals("factory_controller:factory_controller");
    }
}
