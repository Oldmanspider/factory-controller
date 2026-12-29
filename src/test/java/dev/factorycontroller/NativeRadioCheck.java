package dev.factorycontroller;

import java.lang.ref.WeakReference;
import java.util.Set;
import java.util.UUID;

import com.simibubi.create.Create;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock.PanelSlot;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelConnection;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition;
import com.simibubi.create.content.redstone.link.LinkBehaviour;
import com.simibubi.create.content.redstone.link.RedstoneLinkBlock;
import com.simibubi.create.content.redstone.link.RedstoneLinkBlockEntity;
import com.simibubi.create.content.redstone.link.RedstoneLinkNetworkHandler.Frequency;
import net.createmod.catnip.data.Couple;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.DyedItemColor;
import net.minecraft.world.level.block.state.BlockState;

/** Real Create networks, two layout-local BEs at the same coordinates, hosts that reject chunk I/O. */
final class NativeRadioCheck {
    static void run(RegistryAccess registries, BlockState gauge, BlockState link) {
        var host = new TestHost();
        var remote = new TestHost();
        var network = Create.REDSTONE_LINK_NETWORK_HANDLER;
        var pos = BlockPos.ZERO; // Native read normally disarms a receiver here if LastKnownPosition is absent.
        var target = new FactoryPanelPosition(pos.east(), PanelSlot.TOP_LEFT);
        var world = new FactoryWorld(host, UUID.randomUUID());
        var rx = link.setValue(RedstoneLinkBlock.RECEIVER, true);
        var tx = link.setValue(RedstoneLinkBlock.RECEIVER, false);
        var first = new ItemStack(Items.LEATHER_HELMET);
        first.set(DataComponents.DYED_COLOR, new DyedItemColor(0x246ABC, true));
        var last = new ItemStack(Items.GOLD_INGOT, 17);
        var key = Couple.create(Frequency.of(first.copy()), Frequency.of(last.copyWithCount(1)));
        network.onLoadWorld(host);
        network.onLoadWorld(remote);
        try {
            int baseline = network.globalPowerVersion.get();
            assert world.setBlock(pos, rx) && world.setBlock(target.pos(), gauge) && world.enablePanel(target);
            var panel = world.panelAt(target);
            var level = (FactoryLevel) panel.getWorld();
            var radio = level.radio;
            var entity = (RedstoneLinkBlockEntity) level.getBlockEntity(pos);
            assert entity.getBehaviour(LinkBehaviour.TYPE) == null; // No global initialization/unload hook.
            var edge = new FactoryPanelConnection(new FactoryPanelPosition(pos, PanelSlot.TOP_LEFT), 1);
            panel.targetedByLinks.put(pos, edge);
            entity.panelSupport.connect(panel);
            assert world.configureLink(pos, first, last);
            first.remove(DataComponents.DYED_COLOR);
            radio.channel(pos, 0).remove(DataComponents.DYED_COLOR);
            assert Frequency.of(radio.channel(pos, 0)).equals(key.getFirst());
            assert last.getCount() == 17 && radio.channel(pos, 1).getCount() == 1;
            var saved = radio.save(pos, registries);
            assert saved.getAllKeys().equals(Set.of("FrequencyFirst", "FrequencyLast"));
            for (int bad = 0; bad < 4; bad++) {
                var broken = saved.copy();
                var item = broken.getCompound("FrequencyFirst");
                switch (bad) {
                    case 0 -> item.putInt("count", 0);
                    case 1 -> item.putInt("count", 2);
                    case 2 -> item.getCompound("components").putString("minecraft:dyed_color", "broken");
                    case 3 -> item.getCompound("components").putInt("absent:unknown_dye", 1);
                }
                try {
                    radio.restore(pos, true, broken, registries);
                    throw new AssertionError("Retuned a damaged channel: " + bad);
                } catch (IllegalArgumentException rejected) { assert radio.save(pos, registries).equals(saved); }
            }
            saved.remove("FrequencyFirst");
            try {
                radio.restore(pos, true, saved, registries);
                throw new AssertionError("Accepted an incomplete channel");
            } catch (IllegalArgumentException expected) { }
            radio.receive(world.boards(), key::equals);
            assert panel.redstonePowered && entity.getReceivedSignal() == 15 && radio.powered(pos);
            assert world.getBlockState(pos) == rx;
            var peer = new FactoryWorld(host, world.frequency(), world.save(registries), registries);
            try {
                var other = peer.panelAt(target);
                var peerLevel = (FactoryLevel) other.getWorld();
                var peerEntity = (RedstoneLinkBlockEntity) peerLevel.getBlockEntity(pos);
                other.targetedByLinks.get(pos).cachedSource = new WeakReference<>(entity.panelSupport);
                peerLevel.radio.receive(peer.boards(), network::hasAnyLoadedPower);
                assert !other.redstonePowered && panel.redstonePowered && peerEntity.getReceivedSignal() == 0;
                assert other.targetedByLinks.get(pos).cachedSource.get() == peerEntity.panelSupport;
                assert world.setBlock(pos, tx) && !entity.panelSupport.isOutput() && !radio.powered(pos);
                radio.receive(world.boards(), key::equals);
                assert !panel.redstonePowered && entity.getReceivedSignal() == 0;
                panel.satisfied = true;
                panel.waitingForNetwork = false;
                panel.count = 1;
                assert panel.getFilter().isEmpty() && radio.outputs(world.boards()).isEmpty() && entity.getSignal() == 0;
                assert panel.setFilter(new ItemStack(Items.GOLD_INGOT));
                panel.count = 1;
                panel.satisfied = true;
                panel.waitingForNetwork = false;
                var otherSlot = new FactoryPanelPosition(target.pos(), PanelSlot.BOTTOM_RIGHT);
                assert world.enablePanel(otherSlot);
                var empty = world.panelAt(otherSlot);
                empty.targetedByLinks.put(pos, new FactoryPanelConnection(new FactoryPanelPosition(pos, PanelSlot.TOP_LEFT), 1));
                empty.satisfied = true;
                empty.waitingForNetwork = false;
                empty.count = 8;
                assert radio.outputs(world.boards()).equals(Set.of(key)) && entity.getSignal() == 15;
                assert panel.setFilter(ItemStack.EMPTY);
                panel.satisfied = true;
                assert radio.outputs(world.boards()).isEmpty() && entity.getSignal() == 0;
                assert panel.setFilter(new ItemStack(Items.GOLD_INGOT));
                panel.count = 1;
                panel.satisfied = true;
                panel.waitingForNetwork = false;
                assert radio.outputs(world.boards()).equals(Set.of(key)) && entity.getSignal() == 15;
                radio.publish(world.boards(), level, pos);
                assert entity.getSignal() == 0 && network.globalPowerVersion.get() == baseline;
                assert network.networksIn(host).isEmpty() && network.networksIn(remote).isEmpty();

                // Only the terminal projection may cross the level boundary. Its signal is visible
                // to a global query from a different Level, not through either schematic's coordinates.
                var origin = new BlockPos(431, 84, -102);
                radio.publish(world.boards(), remote, origin);
                var nodes = network.networksIn(remote).get(key);
                assert network.networksIn(host).isEmpty() && nodes.size() == 1;
                var source = nodes.iterator().next();
                assert source.getLocation().equals(origin) && source.getTransmittedStrength() == entity.getSignal();
                peerLevel.radio.receive(peer.boards(), network::hasAnyLoadedPower);
                assert other.redstonePowered && peerEntity.getReceivedSignal() == 15;
                world.pause();
                peerLevel.radio.receive(peer.boards(), network::hasAnyLoadedPower);
                assert !source.isAlive() && !other.redstonePowered && !radio.powered(pos);
                assert world.setBlock(pos, rx) && entity.panelSupport.isOutput();
                radio.receive(world.boards(), key::equals);
                assert entity.getReceivedSignal() == 15;
                assert world.configureLink(pos, ItemStack.EMPTY, last) && !radio.powered(pos);
                assert radio.channel(pos, 0).isEmpty() && radio.channel(pos, 1).is(Items.GOLD_INGOT);
                assert world.setBlock(pos, tx);
                radio.publish(world.boards(), host, origin.east());
                assert network.networksIn(host).size() == 1 && network.networksIn(remote).isEmpty();
                world.release();
                assert network.networksIn(host).isEmpty() && !entity.hasLevel() && entity.getSignal() == 0;
            } finally {
                peer.release();
            }
        } finally {
            world.release();
            network.onUnloadWorld(remote);
            network.onUnloadWorld(host);
        }
        System.out.println("PASS: native link channels, isolated behaviour ticks, terminal projection and withdrawal");
    }
}
