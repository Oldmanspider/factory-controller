package dev.factorycontroller;

import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

import com.simibubi.create.content.logistics.BigItemStack;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock.PanelSlot;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelConnection;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition;
import com.simibubi.create.content.logistics.packagerLink.RequestPromise;
import com.simibubi.create.foundation.utility.CreateLang;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.state.BlockState;

final class BoardDataCheck {
    private static final String KEY = CreateLang.asId(PanelSlot.BOTTOM_LEFT.name());

    static void run(RegistryAccess registries, BlockState gauge) {
        var host = new TestHost();
        var frequency = UUID.randomUUID();
        var world = new FactoryWorld(host, frequency);
        var input = new FactoryPanelPosition(BlockPos.ZERO, PanelSlot.TOP_LEFT);
        var output = new FactoryPanelPosition(BlockPos.ZERO, PanelSlot.BOTTOM_LEFT);
        assert world.setBlock(BlockPos.ZERO, gauge) && world.enablePanel(input) && world.enablePanel(output);
        var panel = world.panelAt(output);
        var named = new ItemStack(Items.STICK);
        named.set(DataComponents.CUSTOM_NAME, Component.literal("Batch"));
        assert panel.setFilter(named);
        panel.activeCraftingArrangement = List.of(ItemStack.EMPTY, new ItemStack(Items.STONE));
        panel.targetedBy.put(input, new FactoryPanelConnection(input, 2));
        world.panelAt(input).targeting.add(output);
        world.boardAt(BlockPos.ZERO).restocker = true;
        panel.restockerPromises.add(new RequestPromise(new BigItemStack(named, 2)));
        var saved = world.save(registries);
        world.release();

        var copy = saved.copy();
        var restored = new FactoryWorld(host, frequency, saved, registries);
        assert saved.equals(copy) && restored.panelAt(input).getFilter().isEmpty();
        assert ItemStack.isSameItemSameComponents(restored.panelAt(output).getFilter(), named);
        assert restored.panelAt(output).activeCraftingArrangement.getFirst().isEmpty();
        assert restored.panelAt(output).restockerPromises.flatten(false).size() == 1;
        restored.release();

        var board = saved.getList("Blocks", Tag.TAG_COMPOUND).getCompound(0).getCompound("Board");
        reject(registries, board, p -> p.getCompound("Filter").getCompound("components").putInt("missing:component", 1));
        reject(registries, board, p -> p.getCompound("Filter").putInt("count", 0));
        reject(registries, board, p -> p.getList("Craft", Tag.TAG_COMPOUND).getCompound(1).putString("id", "missing:item"));
        reject(registries, board, p -> p.remove("Craft"));
        reject(registries, board, p -> p.putString("TargetedByLinks", "bad"));
        reject(registries, board, p -> p.getList("Targeting", Tag.TAG_COMPOUND).add(new CompoundTag()));
        reject(registries, board, p -> p.getList("TargetedBy", Tag.TAG_COMPOUND).getCompound(0).remove("position"));
        reject(registries, board, p -> {
            var inputs = p.getList("TargetedBy", Tag.TAG_COMPOUND);
            inputs.add(inputs.getCompound(0).copy());
        });
        reject(registries, board, p -> p.getCompound("Promises").getList("List", Tag.TAG_COMPOUND).getCompound(0)
                .getCompound("promised_stack").getCompound("item_stack").putString("id", "missing:item"));
        board.getCompound(KEY).getCompound("Filter").putString("id", "missing:item");
        try {
            new FactoryWorld(host, frequency, saved, registries).release();
            throw new AssertionError("Missing filter silently became an empty item");
        } catch (IllegalArgumentException expected) { }
        System.out.println("PASS: saved gauge filters, components, craft cells, connections and promises fail closed");
    }

    private static void reject(RegistryAccess registries, CompoundTag board, Consumer<CompoundTag> damage) {
        var bad = board.copy();
        damage.accept(bad.getCompound(KEY));
        try {
            BoardData.validate(bad, registries);
            throw new AssertionError("Accepted damaged factory panel: " + bad.getCompound(KEY));
        } catch (IllegalArgumentException expected) { }
    }
}
