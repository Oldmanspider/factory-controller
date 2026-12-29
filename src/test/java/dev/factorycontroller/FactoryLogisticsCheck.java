package dev.factorycontroller;

import java.lang.ref.WeakReference;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import com.simibubi.create.Create;
import com.simibubi.create.content.logistics.BigItemStack;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBehaviour;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock.PanelSlot;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelConnection;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition;
import com.simibubi.create.content.logistics.packager.InventorySummary;
import com.simibubi.create.content.logistics.packager.PackagerBlockEntity;
import com.simibubi.create.content.logistics.packager.PackagingRequest;
import com.simibubi.create.content.logistics.packagerLink.LogisticallyLinkedBehaviour;
import com.simibubi.create.content.logistics.packagerLink.LogisticsManager;
import com.simibubi.create.content.logistics.packagerLink.LogisticsNetwork;
import com.simibubi.create.content.logistics.packagerLink.PackagerLinkBlockEntity;
import com.simibubi.create.content.logistics.packagerLink.RequestPromise;
import com.simibubi.create.content.logistics.stockTicker.PackageOrderWithCrafts;
import com.simibubi.create.content.redstone.link.RedstoneLinkBlock;
import com.simibubi.create.content.redstone.link.RedstoneLinkBlockEntity;
import com.simibubi.create.content.redstone.link.RedstoneLinkNetworkHandler.Frequency;
import com.simibubi.create.foundation.blockEntity.behaviour.BlockEntityBehaviour;
import com.simibubi.create.foundation.blockEntity.behaviour.inventory.CapManipulationBehaviourBase.InterfaceProvider;
import com.simibubi.create.foundation.blockEntity.behaviour.inventory.InvManipulationBehaviour;
import com.simibubi.create.infrastructure.config.AllConfigs;
import com.simibubi.create.infrastructure.config.CServer;
import net.createmod.catnip.config.ConfigBase;
import net.createmod.catnip.data.Couple;
import net.neoforged.neoforge.common.ModConfigSpec;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;

/** No live server, chunks or stock links. Exercise Create's real planner against a controlled packager. */
final class FactoryLogisticsCheck {
    private static final FactoryPanelPosition INPUT = new FactoryPanelPosition(BlockPos.ZERO, PanelSlot.TOP_LEFT);
    private static final FactoryPanelPosition EXTRA = new FactoryPanelPosition(BlockPos.ZERO, PanelSlot.TOP_RIGHT);
    private static final FactoryPanelPosition OUTPUT = new FactoryPanelPosition(BlockPos.ZERO, PanelSlot.BOTTOM_LEFT);

    private static final class TestPackager extends PackagerBlockEntity {
        final InventorySummary items = new InventorySummary();
        boolean partialExtraction;
        int attempts;
        PackageOrderWithCrafts order;
        String address;

        TestPackager() { super(BlockEntityType.BARREL, BlockPos.ZERO, Blocks.BARREL.defaultBlockState()); }

        @Override public void addBehaviours(List<BlockEntityBehaviour> behaviours) {
            targetInventory = new InvManipulationBehaviour(this, InterfaceProvider.oppositeOfBlockFacing());
        }
        @Override public InventorySummary getAvailableItems() { return items; }
        @Override public void flashLink() {}
        @Override public void notifyUpdate() {}
        @Override public void attemptToSend(List<PackagingRequest> requests) {
            attempts++;
            for (var request : requests) {
                if (request.context() != null) order = request.context();
                address = request.address();
                request.subtract(partialExtraction ? 1 : request.getCount());
            }
            requests.clear();
        }
    }

    private static FactoryWorld layout(TestHost host, UUID frequency, BlockState gauge) {
        var world = new FactoryWorld(host, frequency);
        assert world.setBlock(BlockPos.ZERO, gauge);
        var board = world.boardAt(BlockPos.ZERO);
        for (var slot : PanelSlot.values()) {
            assert board.panels.get(slot).getClass() == FactoryPanelBehaviour.class;
            assert board.panels.get(slot) == board.getBehaviour(FactoryPanelBehaviour.getTypeForSlot(slot));
        }
        assert world.enablePanel(INPUT) && world.enablePanel(EXTRA) && world.enablePanel(OUTPUT);
        assert world.panelAt(INPUT).setFilter(new ItemStack(Items.OAK_PLANKS));
        assert world.panelAt(EXTRA).setFilter(new ItemStack(Items.OAK_PLANKS));
        var output = world.panelAt(OUTPUT);
        assert output.setFilter(new ItemStack(Items.STICK));
        output.count = 4;
        output.upTo = true;
        output.recipeOutput = 4;
        output.recipeAddress = "Assembly";
        output.targetedBy.put(INPUT, new FactoryPanelConnection(INPUT, 1));
        output.targetedBy.put(EXTRA, new FactoryPanelConnection(EXTRA, 1));
        output.activeCraftingArrangement = List.of(new ItemStack(Items.OAK_PLANKS), ItemStack.EMPTY,
                ItemStack.EMPTY, new ItemStack(Items.OAK_PLANKS), ItemStack.EMPTY, ItemStack.EMPTY,
                ItemStack.EMPTY, ItemStack.EMPTY, ItemStack.EMPTY);
        return world;
    }

    private static final class Fixture implements AutoCloseable {
        final UUID frequency;
        final TestPackager packager = new TestPackager();
        final PackagerLinkBlockEntity link = new PackagerLinkBlockEntity(BlockEntityType.BARREL, BlockPos.ZERO,
                Blocks.BARREL.defaultBlockState()) {
            @Override public PackagerBlockEntity getPackager() { return packager; }
        };

        Fixture(UUID frequency, ItemStack input, int count) {
            this.frequency = frequency;
            link.setLevel(new TestHost());
            link.behaviour.freqId = frequency;
            packager.items.add(input, count);
            assert Create.LOGISTICS.logisticsNetworks.putIfAbsent(frequency, new LogisticsNetwork(frequency)) == null;
            LogisticallyLinkedBehaviour.keepAlive(link.behaviour);
        }

        @Override public void close() {
            LogisticallyLinkedBehaviour.remove(link.behaviour);
            LogisticsManager.ACCURATE_SUMMARIES.invalidate(frequency);
            LogisticsManager.SUMMARIES.invalidate(frequency);
            Create.LOGISTICS.logisticsNetworks.remove(frequency);
        }
    }

    private static void configure() {
        try {
            var server = new CServer();
            var field = AllConfigs.class.getDeclaredField("server");
            field.setAccessible(true);
            field.set(null, server);
            var timer = server.logistics.factoryGaugeTimer;
            timer.register(new ModConfigSpec.Builder());
            var value = ConfigBase.CValue.class.getDeclaredField("value");
            value.setAccessible(true);
            var cached = ModConfigSpec.ConfigValue.class.getDeclaredField("cachedValue");
            cached.setAccessible(true);
            cached.set(value.get(timer), 5);
        } catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
    }

    static void checkImported(FactoryWorld world, FactoryPanelPosition key, ItemStack wood) {
        try (var fixture = new Fixture(world.frequency(), wood, 10)) {
            var storage = (FactoryLevel) world.boardAt(key.pos()).getLevel();
            world.start(Level.OVERWORLD, BlockPos.ZERO);
            storage.tickGauges(true);
            storage.tickGauges(true); // Native display samples are taken before requests, not after them.
            var packager = fixture.packager;
            assert packager.attempts == 1 && packager.address.equals("装配");
            var order = packager.order;
            assert order.orderedStacksMatchOrderedRecipes() && order.stacks().size() == 1;
            var grid = world.panelAt(key).activeCraftingArrangement;
            var sent = order.getCraftingInformation();
            assert sent.size() == grid.size();
            for (int i = 0; i < grid.size(); i++) assert ItemStack.matches(grid.get(i), sent.get(i).stack);
            assert order.stacks().getFirst().count == 2 && ItemStack.isSameItemSameComponents(order.stacks().getFirst().stack, wood);
            assert world.panelAt(key).getPromised() == 4;
            world.pause();
        }
    }

    static void wireless(BlockState gauge, BlockState link) {
        var frequency = UUID.randomUUID();
        var world = layout(new TestHost(), frequency, gauge);
        var receive = BlockPos.ZERO.west();
        var send = BlockPos.ZERO.east();
        var iron = new ItemStack(Items.IRON_INGOT);
        var gold = new ItemStack(Items.GOLD_INGOT);
        var inputKey = Couple.create(Frequency.of(iron), Frequency.of(gold));
        var outputKey = Couple.create(Frequency.of(gold), Frequency.of(iron));
        try (var fixture = new Fixture(frequency, new ItemStack(Items.OAK_PLANKS), 12)) {
            assert world.setBlock(receive, link.setValue(RedstoneLinkBlock.RECEIVER, true));
            assert world.setBlock(send, link.setValue(RedstoneLinkBlock.RECEIVER, false));
            assert world.configureLink(receive, iron, gold) && world.configureLink(send, gold, iron);
            var panel = world.panelAt(OUTPUT);
            var level = (FactoryLevel) panel.getWorld();
            for (var pos : List.of(receive, send))
                panel.targetedByLinks.put(pos, new FactoryPanelConnection(new FactoryPanelPosition(pos, PanelSlot.TOP_LEFT), 1));
            var receiver = (RedstoneLinkBlockEntity) level.getBlockEntity(receive);
            var sender = (RedstoneLinkBlockEntity) level.getBlockEntity(send);
            var edge = panel.targetedByLinks.get(receive);
            edge.cachedSource = new WeakReference<>(sender.panelSupport);
            world.start(Level.OVERWORLD, BlockPos.ZERO);
            for (int i = 0; i < 15; i++) {
                level.radio.receive(world.boards(), inputKey::equals);
                level.tickGauges(true);
                assert panel.redstonePowered && level.radio.outputs(world.boards()).isEmpty();
            }
            assert edge.cachedSource.get() == receiver.panelSupport && receiver.getReceivedSignal() == 15;
            assert fixture.packager.attempts == 0 && world.panelAt(INPUT).getLevelInStorage() == 12;
            level.radio.receive(world.boards(), key -> false);
            level.tickGauges(true);
            assert !panel.redstonePowered && fixture.packager.attempts == 0; // Native one-tick unlock delay.
            level.tickGauges(true);
            assert fixture.packager.attempts == 1 && panel.getPromised() == 4;
            level.tickGauges(true);
            assert panel.promisedSatisfied && !panel.satisfied && level.radio.outputs(world.boards()).isEmpty();

            var queue = Create.LOGISTICS.getQueuedPromises(frequency);
            queue.itemEnteredSystem(panel.getFilter(), 4);
            fixture.packager.items.add(panel.getFilter(), 4);
            LogisticsManager.SUMMARIES.invalidate(frequency);
            // No registered confirmation chime in the standalone JVM. Suppress just the rising-edge
            // sound; Create still recomputes satisfaction and updates the cached counts from stock.
            panel.satisfied = true;
            level.tickGauges(true);
            var sample = FactorySnapshot.capture(world, false).gauges().stream()
                    .filter(g -> g.key().equals(OUTPUT)).findFirst().orElseThrow();
            assert sample.stock() == 4 && sample.promised() == 0 && sample.satisfied();
            assert level.radio.outputs(world.boards()).equals(Set.of(outputKey));
            assert sender.panelSupport.getLinkedPanels().equals(List.of(OUTPUT));
            panel.count = 0;
            level.tickGauges(true);
            assert level.radio.outputs(world.boards()).isEmpty();
            panel.count = 4;
            level.tickGauges(false);
            assert panel.waitingForNetwork && level.radio.outputs(world.boards()).isEmpty();
            panel.satisfied = true; // Same chime guard when the network comes back.
            level.tickGauges(true);
            assert !panel.waitingForNetwork && fixture.packager.attempts == 1;
            assert level.radio.outputs(world.boards()).equals(Set.of(outputKey));
            System.out.println("PASS: wireless lock -> native countdown -> one order -> stock arrival -> native radio output");
        } finally { world.release(); }
    }

    static void run(RegistryAccess registries, BlockState gauge) {
        configure();
        var host = new TestHost();
        var frequency = UUID.randomUUID();
        var wood = new ItemStack(Items.OAK_PLANKS);
        try (var fixture = new Fixture(frequency, wood, 12)) {
            var packager = fixture.packager;
            var queue = Create.LOGISTICS.getQueuedPromises(frequency);
            var first = layout(host, frequency, gauge);
            var peer = layout(host, frequency, gauge);
            var board = (FactoryWorldCheck.TestBoard) first.boardAt(BlockPos.ZERO);
            var storage = (FactoryLevel) board.getLevel();
            var other = (FactoryLevel) peer.boardAt(BlockPos.ZERO).getLevel();
            var output = first.panelAt(OUTPUT);
            var foreign = peer.panelAt(INPUT);
            foreign.setFilter(new ItemStack(Items.DIAMOND));
            first.panelAt(INPUT).setNetwork(UUID.randomUUID());
            output.setNetwork(UUID.randomUUID());
            output.targetedBy.get(INPUT).cachedSource = new WeakReference<>(foreign);
            storage.tickGauges(true);
            assert board.ticks == 0;
            first.start(Level.OVERWORLD, BlockPos.ZERO);
            storage.tickGauges(false);
            assert output.waitingForNetwork && board.ticks == 0 && packager.attempts == 0;
            assert output.network.equals(frequency) && first.panelAt(INPUT).network.equals(frequency);
            output.redstonePowered = true;
            storage.tickGauges(true);
            assert board.ticks == 1 && board.initializations == 1 && board.lazy == 1 && packager.attempts == 0;
            output.checkForRedstoneInput();
            storage.tickGauges(true);
            assert packager.attempts == 0;
            storage.tickGauges(true);
            assert packager.attempts == 1 && packager.address.equals("Assembly");
            assert packager.order.stacks().size() == 1 && packager.order.stacks().getFirst().count == 2;
            assert packager.order.orderedStacksMatchOrderedRecipes() && packager.order.getCraftingInformation().size() == 9;
            assert packager.order.getCraftingInformation().get(1).stack.isEmpty();
            foreign.setFilter(wood.copy());
            peer.start(Level.OVERWORLD, BlockPos.ZERO);
            for (int i = 0; i < 50; i++) {
                other.tickGauges(true);
                storage.tickGauges(true);
            }
            assert board.ticks == 53 && board.initializations == 1 && board.lazy > 1;
            assert peer.panelAt(OUTPUT).promisedSatisfied && output.promisedSatisfied && packager.attempts == 1;
            assert queue.flatten(false).getFirst().ticksExisted == 0;
            var saved = first.save(registries);
            var custom = output.getFilter().copy();
            custom.set(DataComponents.CUSTOM_NAME, Component.literal("different"));
            queue.add(new RequestPromise(0, new BigItemStack(custom, 7)));
            assert !FactoryLogistics.clearPromises(first, frequency, OUTPUT);
            first.pause();
            assert !FactoryLogistics.clearPromises(first, frequency, OUTPUT);
            first.publish();
            assert !FactoryLogistics.clearPromises(first, UUID.randomUUID(), OUTPUT);
            assert peer.panelAt(OUTPUT).getPromised() == 4;
            assert FactoryLogistics.clearPromises(first, frequency, OUTPUT);
            assert peer.panelAt(OUTPUT).getPromised() == 0 && !output.forceClearPromises && packager.attempts == 1;
            assert queue.getTotalPromisedAndRemoveExpired(custom, -1) == 7;
            queue.forceClear(custom);
            queue.add(new RequestPromise(0, new BigItemStack(output.getFilter(), 4)));
            System.out.println("PASS: explicit native clear across layouts, exact components, unpublished/running/foreign veto");
            first.release();
            peer.release();
            var restored = new FactoryWorld(host, frequency, saved, registries);
            var restoredBoard = (FactoryWorldCheck.TestBoard) restored.boardAt(BlockPos.ZERO);
            var level = (FactoryLevel) restoredBoard.getLevel();
            var status = FactorySnapshot.capture(restored, false);
            assert status.gauges().stream().anyMatch(p -> p.key().equals(OUTPUT) && p.promised() == 4);
            assert status.gauges().stream().anyMatch(p -> p.key().equals(INPUT) && p.stock() == 12);
            level.tickGauges(true);
            assert packager.attempts == 1;
            output = restored.panelAt(OUTPUT);
            queue.itemEnteredSystem(output.getFilter(), 4);
            output.count = 1;
            output.upTo = false;
            assert FactoryLogistics.target(output) == 64;
            for (int i = 0; i < 5; i++) level.tickGauges(true);
            assert packager.attempts == 1;
            level.tickGauges(true);
            assert packager.attempts == 2;
            queue.forceClear(output.getFilter());
            output.promiseClearingInterval = 0;
            queue.add(new RequestPromise(599, new BigItemStack(output.getFilter(), 64)));
            level.tickGauges(true);
            assert output.promisedSatisfied;
            queue.tick();
            level.tickGauges(true);
            assert output.getPromised() == 0 && !output.promisedSatisfied;
            restoredBoard.restocker = true;
            int ticks = restoredBoard.ticks;
            level.tickGauges(true);
            assert restoredBoard.restocker && output.waitingForNetwork && ticks == restoredBoard.ticks;
            restoredBoard.restocker = false;
            restoredBoard.onTick = () -> restored.removeBlock(BlockPos.ZERO);
            level.tickGauges(true);
            assert restoredBoard.isRemoved() && !restored.running();
            restored.release();
            System.out.println("PASS: original slots, block ticker, lazy/init, real Create requests, shared promises, cooldown, pause and removal");

            var blocked = layout(host, frequency, gauge);
            var panel = blocked.panelAt(OUTPUT);
            int before = packager.attempts;
            for (int i = 0; i < 10; i++) packager.queuedExitingPackages.add(new BigItemStack(new ItemStack(Items.STONE)));
            blocked.start(Level.OVERWORLD, BlockPos.ZERO);
            var blockedLevel = (FactoryLevel) panel.getWorld();
            blockedLevel.tickGauges(true);
            assert packager.attempts == before && queue.flatten(false).isEmpty();
            packager.queuedExitingPackages.clear();
            var named = wood.copy();
            named.set(DataComponents.CUSTOM_NAME, Component.literal("Special"));
            blocked.panelAt(INPUT).setFilter(named);
            for (int i = 0; i < 6; i++) blockedLevel.tickGauges(true);
            assert packager.attempts == before && queue.flatten(false).isEmpty();
            blocked.panelAt(INPUT).setFilter(wood);
            // Leave the upstream partial-extraction policy untouched. There must be no second request loop.
            packager.partialExtraction = true;
            for (int i = 0; i < 12; i++) blockedLevel.tickGauges(true);
            assert packager.attempts == before + 1 && panel.getPromised() == 4 && blocked.running();
            panel.recipeOutput = 65;
            try { blockedLevel.tickGauges(false); throw new AssertionError("oversized item output"); }
            catch (IllegalStateException expected) { assert expected.getMessage().contains("recipe"); }
            panel.recipeOutput = 4;
            panel.targetedBy.get(INPUT).amount = 65;
            try { blockedLevel.tickGauges(false); throw new AssertionError("oversized item input"); }
            catch (IllegalStateException expected) { assert expected.getMessage().contains("input"); }
            panel.targetedBy.get(INPUT).amount = 1;
            panel.activeCraftingArrangement = List.of(new ItemStack(Items.STONE));
            try { blockedLevel.tickGauges(true); throw new AssertionError("Invalid craft"); }
            catch (IllegalStateException expected) { assert expected.getMessage().contains("recipe"); }
            blocked.release();
            System.out.println("PASS: upstream partial-dispatch policy, busy packager, component match and expiry");
        }
    }
}
