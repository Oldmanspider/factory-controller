package dev.factorycontroller;

import java.util.UUID;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock.PanelSlot;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.state.BlockState;

final class PanelCatalogCheck {
    static void run(BlockState stock) {
        var builder = new PanelCatalog.Builder();
        var item = FactoryWorldCheck.addonItem;
        var id = ResourceLocation.parse("test:addon_panel");
        assert !builder.declare("wrong", id) && !builder.declare("test", "test:addon_panel");
        assert !builder.declare("test", ResourceLocation.parse("test:missing"));
        assert builder.declare("test", id) && builder.declare("test", id);
        var frozen = builder.build();
        try {
            builder.bind(item, (b,s,n,p) -> false, false);
            throw new AssertionError("duplicate replaced the standard entry");
        } catch (IllegalStateException expected) { }
        builder.bind(Items.DIRT, (b,s,n,p) -> false, false);
        assert !frozen.accepts(new ItemStack(Items.DIRT));
        assert frozen.accepts(new ItemStack(item));
        System.out.println("PASS: local catalog snapshot, duplicate, idempotent declaration, wrong namespace and malformed IMC");

        var w = new FactoryWorld(new TestHost(), UUID.randomUUID());
        var other = new FactoryWorld(new TestHost(), w.frequency());
        var pos = BlockPos.ZERO;
        try {
            assert w.setBlock(pos, item.getBlock().defaultBlockState()) && other.setBlock(pos, stock);
            var board = w.boardAt(pos);
            var stack = new ItemStack(item);
            var named = stack.copy();
            named.set(DataComponents.CUSTOM_NAME, Component.literal("not a gauge payment"));
            var slot = PanelSlot.TOP_LEFT;
            assert !PanelDevices.add(w, board, slot, new ItemStack(Items.DIRT));
            assert !PanelDevices.add(w, board, slot, named) && !BuildSelection.selectable(named);
            assert !PanelDevices.add(w, other.boardAt(pos), slot, stack);
            assert !PanelDevices.add(other, other.boardAt(pos), slot, stack);
            assert board.activePanels() == 0 && other.activePanels() == 0;
            assert PanelDevices.add(w, board, slot, stack) && !PanelDevices.add(w, board, slot, stack);
            assert board.activePanels() == 1 && stack.getCount() == 1;
            w.start(net.minecraft.world.level.Level.OVERWORLD, pos);
            assert !PanelDevices.add(w, board, PanelSlot.BOTTOM_LEFT, stack);
            assert board.activePanels() == 1;
            System.out.println("PASS: catalog vetoes cross-host, foreign world, arbitrary payment, named stack, occupied and running slots");
        } finally { w.release(); other.release(); }
    }
}
