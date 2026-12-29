package dev.factorycontroller;

import java.util.List;
import java.util.UUID;
import com.simibubi.create.AllBlocks;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock.PanelSlot;
import com.simibubi.create.foundation.blockEntity.behaviour.ValueSettingsBehaviour.ValueSettings;
import net.liukrast.eg.content.logistics.board.pulse.PulseMode;
import net.liukrast.eg.networking.PulsePanelUpdatePacket;
import net.liukrast.eg.networking.PulsePanelPressPacket;
import net.liukrast.eg.registry.EGItems;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.ItemStack;

/** Real FML registry, transformed Create and actual Deployer ports. Only host chunks are absent. */
public final class LiveCheck {
    public static void run() {
        if (!LiveCheck.class.desiredAssertionStatus()) throw new AssertionError("enable probe assertions");
        net.neoforged.fml.config.ConfigTracker.INSTANCE.loadDefaultServerConfigs();
        var host = new TestHost();
        var access = net.minecraft.core.RegistryAccess.fromRegistryOfRegistries(net.minecraft.core.registries.BuiltInRegistries.REGISTRY);
        var freq = UUID.randomUUID();
        var pulse = new FactoryPanelPosition(BlockPos.ZERO, PanelSlot.TOP_LEFT);
        var counter = new FactoryPanelPosition(BlockPos.ZERO, PanelSlot.TOP_RIGHT);
        var gate = new FactoryPanelPosition(BlockPos.ZERO, PanelSlot.BOTTOM_LEFT);
        var led = new FactoryPanelPosition(BlockPos.ZERO, PanelSlot.BOTTOM_RIGHT);
        var keys = List.of(pulse,counter,gate,led);
        var items = List.of(EGItems.PULSE_GAUGE.get(), EGItems.COUNTER_GAUGE.get(), EGItems.LOGIC_GAUGE.get(), EGItems.LED_GAUGE.get());
        var world = new FactoryWorld(host, freq);
        try {
            assert world.setBlock(BlockPos.ZERO, AllBlocks.FACTORY_GAUGE.getDefaultState());
            var board = world.boardAt(BlockPos.ZERO);
            for (int i=0;i<keys.size();i++) {
                var stack = new ItemStack(items.get(i));
                assert BuildSelection.selectable(stack);
                assert PanelDevices.add(world,board,keys.get(i).slot(),stack) : keys.get(i);
                assert world.panelAt(keys.get(i)).getRequiredItems().getRequiredItems().getFirst().stack.is(items.get(i));
            }
            for (var item : items) assert world.materialChecklist().getRequiredAmount(item) == 1 : item;
            var inventory = new net.neoforged.neoforge.items.ItemStackHandler(4);
            for (int i = 0; i < items.size(); ++i) inventory.setStackInSlot(i,new ItemStack(items.get(i)));
            var book = new LayoutBook(host,freq,() -> {});
            try {
                var row = new LayoutBook.Layout();
                row.setStackInSlot(0,com.simibubi.create.AllItems.SCHEMATIC.asStack());
                book.keep(row);
                var paid = book.install(row, world.copyForEdit(access), () -> List.of(inventory));
                assert paid.isEmpty() : paid;
                for (int i = 0; i < 4; i++) assert inventory.getStackInSlot(i).isEmpty();
                var none = new net.neoforged.neoforge.items.ItemStackHandler(0);
                for (int i=0; i<4; i++) {
                    var key = keys.get(i);
                    var remove = new GaugeAction(7,2,row.contentVersion(),GaugeAction.Kind.REMOVE_SLOT,key,key,0,-1,"");
                    var before = row.world();
                    assert book.editGauge(row,remove,ItemStack.EMPTY,none,access).equals("player_full");
                    assert before == row.world() && before.panelAt(key) != null;
                    var error = book.editGauge(row,remove,ItemStack.EMPTY,inventory,access);
                    assert error.isEmpty() : error;
                    assert !book.editGauge(row,remove,ItemStack.EMPTY,inventory,access).isEmpty();
                    assert inventory.getStackInSlot(i).is(items.get(i)) && inventory.getStackInSlot(i).getCount() == 1;
                }
                assert row.world().boardAt(BlockPos.ZERO) == null;
                System.out.println("PROBE PASS four actual materials, failed refund rollback, one refund each and stale replay veto");
            } finally { book.releaseWorlds(); }
            NativePanelEdit.capture(new PulsePanelUpdatePacket(pulse, PulseMode.LEVER.ordinal(), 3, 4, 2), "P", access).apply(world,pulse,access);
            NativePanelEdit.counter(new ValueSettings(0,2)).apply(world,counter,access);
            for (var target : List.of(counter,gate,led)) {
                var from = target.equals(led) ? gate : pulse;
                var edge = new GaugeAction(7,2,0,GaugeAction.Kind.CONNECT,target,from,1,-1,"");
                String err = GaugeEditor.apply(world, edge, ItemStack.EMPTY,access);
                assert err.isEmpty() : target + " " + err;
            }
            var press = NativePanelEdit.capture(new PulsePanelPressPacket(pulse),"",access);
            press.apply(world,pulse,access);
            assert NativeSlots.output(world.panelAt(counter)) == 1;
            assert NativeSlots.output(world.panelAt(gate)) == 1;
            assert NativeSlots.output(world.panelAt(led)) != 0;
            var copy = new FactoryWorld(host,freq,world.save(access),access);
            try {
                assert NativeSlots.output(copy.panelAt(counter)) == 1;
                press.apply(copy,pulse,access);
                assert NativeSlots.output(copy.panelAt(led)) == 0;
                press.apply(copy,pulse,access);
                assert NativeSlots.output(copy.panelAt(counter)) == 2;
                assert NativeSlots.output(world.panelAt(counter)) == 1;
                System.out.println("PROBE PASS native signal edges, count, logic, LED, save/reload and same-frequency isolation");
                press.apply(copy,pulse,access);
                assert NativeSlots.output(copy.panelAt(gate)) == 0;
                copy.pause();
                assert NativeSlots.output(copy.panelAt(gate)) == 0 : "pause overwrote inverted gate state";
                NativePanelEdit.capture(new PulsePanelUpdatePacket(pulse,PulseMode.BUTTON.ordinal(),3,4,1),"P",access).apply(copy,pulse,access);
                press.apply(copy,pulse,access);
                assert NativeSlots.output(copy.panelAt(led)) != 0;
                copy.publish();
                copy.start(net.minecraft.world.level.Level.OVERWORLD,BlockPos.ZERO);
                var level = (FactoryLevel) copy.boardAt(BlockPos.ZERO).getLevel();
                for (int tick = 1; tick <= 3; tick++) {
                    copy.tick(); // chunkless TestHost advances only the clock
                    level.tickGauges(true); // run the actual Create block ticker with the network-ready precondition
                    assert (NativeSlots.output(copy.panelAt(led)) != 0) == (tick < 3) : tick;
                }
                copy.pause();
                assert NativeSlots.output(copy.panelAt(gate)) == 0;
                System.out.println("PROBE PASS late-attach, pause/resume and native board timer through tick 3");
            } finally { copy.release(); }
        } finally { world.release(); }
    }
}
