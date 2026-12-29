package dev.factorycontroller;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import com.simibubi.create.AllBlocks;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock.PanelSlot;
import net.liukrast.deployer.lib.logistics.board.AbstractPanelBehaviour;
import net.liukrast.eg.registry.EGItems;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.ItemStack;

/** Only called by the isolated client probe. No test replacement for a screen, port or packet. */
public final class ScreenCheck extends net.neoforged.neoforge.internal.CommonModLoader {
    public static void run() {
        if (!ScreenCheck.class.desiredAssertionStatus()) throw new AssertionError("enable probe assertions");
        begin(() -> {},false);
        NativeSlots.register(new PanelCatalog.Builder()); // Headless test stops before the resource reload / common setup event.
        var host = new TestHost();
        var world = new FactoryWorld(host, UUID.randomUUID());
        var access = net.minecraft.core.RegistryAccess.fromRegistryOfRegistries(net.minecraft.core.registries.BuiltInRegistries.REGISTRY);
        try (var client = new ClientFactoryLevel(new TestHost(true))) {
            assert world.setBlock(BlockPos.ZERO, AllBlocks.FACTORY_GAUGE.getDefaultState());
            var board = world.boardAt(BlockPos.ZERO);
            var items = List.of(EGItems.PULSE_GAUGE.get(), EGItems.LED_GAUGE.get(), EGItems.COUNTER_GAUGE.get(), EGItems.LOGIC_GAUGE.get());
            for (var slot : PanelSlot.values()) assert PanelDevices.add(world,board,slot,new ItemStack(items.get(slot.ordinal())));
            var snapshot = FactorySnapshot.devices(world,false);
            client.update(snapshot,access);
            assert snapshot.gauges().size() == 4;
            for (var gauge : snapshot.gauges()) {
                var mirror = (AbstractPanelBehaviour)client.behaviour(gauge.key());
                var exits = new ArrayList<NativePanelPage.Result>();
                var page = new NativePanelPage(mirror,exits::add);
                page.screen.onConfirm();
                page.screen.removed();
                assert exits.size() == 1 && exits.getFirst().exit() == NativePanelPage.Exit.CONFIRM;
                assert (exits.getFirst().edit() == null) == gauge.device().type().scroll();
                exits.clear();
                new NativePanelPage(mirror,exits::add).screen.onClose();
                assert exits.size() == 1 && exits.getFirst().exit() == NativePanelPage.Exit.BACK;
                System.out.println("PROBE screen confirm, duplicate removed and reopen/back: " + gauge.device().type());
            }
        } finally { world.release(); }
    }
}
