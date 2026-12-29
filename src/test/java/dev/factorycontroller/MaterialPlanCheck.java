package dev.factorycontroller;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.simibubi.create.content.equipment.toolbox.ToolboxInventory;
import com.simibubi.create.content.logistics.crate.BottomlessItemHandler;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock.PanelSlot;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition;
import io.netty.buffer.Unpooled;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.items.ItemStackHandler;
import net.neoforged.neoforge.network.connection.ConnectionType;

final class MaterialPlanCheck {
    private static final BlockState STONE = Blocks.STONE.defaultBlockState(), DIRT = Blocks.DIRT.defaultBlockState();

    // Catch even transient writes, including a seemingly harmless extract/rollback cycle.
    private static class Probe extends ItemStackHandler {
        boolean checking = true;
        int reads;
        Probe(ItemStack... contents) {
            super(contents.length);
            for (int i = 0; i < contents.length; i++) super.setStackInSlot(i, contents[i]);
        }
        @Override public ItemStack getStackInSlot(int i) {
            reads++;
            return super.getStackInSlot(i);
        }
        @Override public void setStackInSlot(int i, ItemStack stack) {
            assert !checking;
            super.setStackInSlot(i, stack);
        }
        @Override public ItemStack insertItem(int i, ItemStack stack, boolean simulate) {
            assert !checking || simulate;
            return super.insertItem(i, stack, simulate);
        }
        @Override public ItemStack extractItem(int i, int amount, boolean simulate) {
            assert !checking || simulate;
            return super.extractItem(i, amount, simulate);
        }
    }

    private static FactoryWorld world(TestHost host, UUID frequency, BlockState... blocks) {
        var world = new FactoryWorld(host, frequency);
        for (int i = 0; i < blocks.length; i++) assert world.setBlock(BlockPos.ZERO.east(i), blocks[i]);
        return world;
    }

    private static MaterialPlan.Line line(MaterialPlan plan, Item item) {
        return plan.lines().stream().filter(l -> l.item() == item).findFirst().orElseThrow();
    }

    static void run(RegistryAccess registries, BlockState gauge, BlockState link) {
        protectedStorage();
        var host = new TestHost();
        var id = UUID.randomUUID();
        var current = world(host, id, STONE, STONE, DIRT);
        current.materials.record(current.price(BlockPos.ZERO));
        current.materials.record(current.price(BlockPos.ZERO.east())); // dirt is legacy, never paid
        current.publish();
        var staged = world(host, id, STONE, DIRT, DIRT, gauge, link);
        for (int i = 0; i < 2; i++)
            assert staged.enablePanel(new FactoryPanelPosition(BlockPos.ZERO.east(3), PanelSlot.values()[i]));
        var named = new ItemStack(Items.DIRT);
        named.set(DataComponents.CUSTOM_NAME, Component.literal("Not a plain dirt block"));
        var chest = new Probe(new ItemStack(Items.DIRT), named, new ItemStack(Items.COMPARATOR, 3)) {
            @Override public boolean isItemValid(int slot, ItemStack stack) { return !stack.is(Items.STONE); }
        };
        var infinite = new BottomlessItemHandler(() -> { throw new AssertionError("Read a creative crate"); });
        var oldSave = current.save(registries);
        var stageSave = staged.save(registries);
        var plan = MaterialPlan.inspect(current, staged, List.of(chest, infinite, chest));
        assert !plan.ready() && plan.failure().equals("missing_materials") && plan.lines().size() == 4 : plan;
        assert line(plan, Items.STONE).equals(new MaterialPlan.Line(Items.STONE, 1, 0, 0, 1, 1));
        assert line(plan, Items.STONE).paid() == 2 && line(plan, Items.STONE).delta() == -1;
        assert line(plan, Items.DIRT).equals(new MaterialPlan.Line(Items.DIRT, 2, 2, 1, 0, 0));
        assert line(plan, Items.COMPARATOR).equals(new MaterialPlan.Line(Items.COMPARATOR, 2, 2, 0, 0, 0));
        assert line(plan, link.getBlock().asItem()).missing() == 1;
        assert chest.getStackInSlot(1) == named && current.save(registries).equals(oldSave);
        assert staged.save(registries).equals(stageSave) && staged.materials.empty();
        codec(registries, plan);
        staged.release();

        var same = world(host, id, STONE, STONE);
        var unused = new Probe(ItemStack.EMPTY);
        var even = MaterialPlan.inspect(current, same, List.of(unused));
        assert MaterialPlan.inspect(current, same, () -> { throw new AssertionError("Scanned storage for zero delta"); }).ready();
        assert unused.reads == 0 && even.ready() && even.lines().getFirst().delta() == 0;
        assert even.lines().getFirst().paid() == 2 && even.lines().size() == 1;
        same.release();

        var swap = world(host, id, DIRT);
        var delta = current.materials.difference(swap.price(null), null);
        var tooMany = new Probe() {
            @Override public int getSlots() { return 32_769; }
        };
        var rejected = MaterialPlan.inspect(current, swap, List.of(tooMany));
        assert rejected.failure().equals("storage_error") && rejected.lines().size() == 2;
        assert MaterialExchange.settle(delta, () -> List.of(tooMany)).equals(rejected.failure()) && tooMany.reads == 0;
        var partial = new Probe(new ItemStack(Items.DIRT, 2), new ItemStack(Items.STONE, 63));
        var full = MaterialPlan.inspect(current, swap, List.of(partial));
        assert full.failure().equals("no_space") && !full.ready() && line(full, Items.STONE).overflow() == 1;
        assert MaterialExchange.settle(delta, () -> List.of(partial)).equals(full.failure());
        var empty = new Probe(ItemStack.EMPTY) {
            @Override public int getSlotLimit(int slot) { return 1; }
        };
        var fits = MaterialPlan.inspect(current, swap, List.of(partial, empty));
        assert fits.ready() && !fits.conditional() && line(fits, Items.STONE).refund() == 2;
        partial.checking = empty.checking = false;
        assert MaterialExchange.settle(delta, () -> List.of(partial, empty)).isEmpty();
        assert partial.getStackInSlot(0).getCount() == 1 && partial.getStackInSlot(1).getCount() == 64;
        assert empty.getStackInSlot(0).is(Items.STONE) && empty.getStackInSlot(0).getCount() == 1;

        // No definitive insertion simulation is possible until the slot is really empty.
        var restricted = new Probe(new ItemStack(Items.DIRT)) {
            @Override public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
                assert !checking;
                return stack;
            }
        };
        var uncertain = MaterialPlan.inspect(current, swap, List.of(restricted));
        assert uncertain.ready() && uncertain.conditional();
        restricted.checking = false;
        assert MaterialExchange.settle(delta, () -> List.of(restricted)).equals("no_space");
        assert ItemStack.matches(restricted.getStackInSlot(0), new ItemStack(Items.DIRT));
        var free = new Probe(new ItemStack(Items.DIRT));
        assert MaterialPlan.inspect(current, swap, List.of(free)).equals(uncertain);
        free.checking = false;
        assert MaterialExchange.settle(delta, () -> List.of(free)).isEmpty();
        assert ItemStack.matches(free.getStackInSlot(0), new ItemStack(Items.STONE, 2));
        swap.release();
        current.release();

        // Same item ID on both sides, but component variants cannot cancel. No component on wire.
        var special = world(host, id, DIRT);
        var ledger = new MaterialLedger();
        ledger.put(BlockPos.ZERO, MaterialLedger.Receipt.of(Map.of(new FactoryMaterials.Key(named), 1), 0));
        special.materials.record(new FactoryMaterials.Bill(ledger, BlockPos.ZERO));
        var plain = world(host, id, DIRT);
        var variants = MaterialPlan.inspect(special, plain, List.of());
        assert variants.lines().equals(List.of(new MaterialPlan.Line(Items.DIRT, 1, 1, 1, 1, 1)));
        assert variants.lines().getFirst().delta() == 0 && !variants.ready();
        codec(registries, variants);
        packetBudget(registries);
        special.release();
        plain.release();
        System.out.println("PASS: read-only whole blueprint, legacy credit, components, shortage + overflow, conditional refunds and bounded codec");
    }

    private static void packetBudget(RegistryAccess registries) {
        long max = 128L * 128 * 128 * 64 * 99;
        assert MaterialPlan.MAX_COUNT == max && MaterialPlan.MAX_LINES == 16_384;
        var row = new MaterialPlan.Line(Items.STONE, max, max, max, max, max);
        assert row.paid() == max && row.delta() == 0;
        try { new MaterialPlan.Line(Items.STONE, max, 0, 0, 1, 0); throw new AssertionError("Excess paid count"); }
        catch (IllegalArgumentException expected) { }
        var large = new MaterialPlan("missing_materials", false, Collections.nCopies(MaterialPlan.MAX_LINES, row));
        var buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), registries, ConnectionType.NEOFORGE);
        try {
            MaterialPlan.CODEC.encode(buf, large);
            assert buf.readableBytes() <= 491_525;
            assert MaterialPlan.CODEC.decode(buf).equals(large) && !buf.isReadable();
            buf.writeByte(0).writeBoolean(false);
            buf.writeVarInt(1).writeVarInt(Item.getId(Items.STONE)).writeVarLong(max + 1).writeVarLong(0)
                    .writeVarLong(0).writeVarLong(0).writeVarLong(0);
            try { MaterialPlan.CODEC.decode(buf); throw new AssertionError("Excess material count"); }
            catch (IllegalArgumentException expected) { }
        } finally { buf.release(); }

        var key = new FactoryMaterials.Key(new ItemStack(Items.STONE));
        var storage = new Probe(new ItemStack(Items.STONE, 2), ItemStack.EMPTY);
        var debit = Map.of(key, max);
        var refund = Map.of(key, -max);
        assert MaterialExchange.inspect(debit, List.of(storage)).remaining().get(key) == max - 2;
        assert MaterialExchange.inspect(refund, List.of(storage)).remaining().get(key) == -max + 126;
        assert MaterialExchange.settle(debit, () -> List.of(storage)).equals("missing_materials");
        assert MaterialExchange.settle(refund, () -> List.of(storage)).equals("no_space");
        assert storage.getStackInSlot(0).getCount() == 2 && storage.getStackInSlot(1).isEmpty();
        assert MaterialExchange.inspect(Map.of(key, Long.MIN_VALUE), List.of(storage)).failure().equals("storage_error");
    }

    private static void protectedStorage() {
        var tool = new ToolboxInventory(null) {
            @Override public int getSlots() { throw new AssertionError("Scanned a compacting toolbox"); }
        };
        var key = new FactoryMaterials.Key(new ItemStack(Items.STONE));
        assert MaterialExchange.inspect(Map.of(key, -1L), List.of(tool)).failure().equals("no_space");
        assert MaterialExchange.settle(Map.of(key, 1L), () -> List.of(tool)).equals("missing_materials");
        var chest = Blocks.CHEST.defaultBlockState().setValue(net.minecraft.world.level.block.ChestBlock.TYPE,
                net.minecraft.world.level.block.state.properties.ChestType.LEFT);
        var front = new net.minecraft.world.level.block.entity.ChestBlockEntity(BlockPos.ZERO, chest);
        var otherPos = BlockPos.ZERO.relative(net.minecraft.world.level.block.ChestBlock.getConnectedDirection(chest));
        var back = new net.minecraft.world.level.block.entity.ChestBlockEntity(otherPos, Blocks.CHEST.defaultBlockState());
        var table = net.minecraft.world.level.storage.loot.BuiltInLootTables.SIMPLE_DUNGEON;
        back.setLootTable(table, 77);
        try {
            MaterialExchange.checkStorage(front, p -> p.equals(otherPos) ? back : null);
            throw new AssertionError("Opened the untouched half of a loot chest");
        } catch (MaterialExchange.UnopenedStorage expected) { assert back.getLootTable() == table; }
        try {
            MaterialExchange.checkStorage(back, p -> null);
            throw new AssertionError("Opened a loot chest");
        } catch (MaterialExchange.UnopenedStorage expected) { assert back.getLootTableSeed() == 77; }
        back.setLootTable(null);
        MaterialExchange.checkStorage(front, p -> p.equals(otherPos) ? back : null);
        var pair = new net.minecraft.world.CompoundContainer(front, back);
        var doubleChest = new net.neoforged.neoforge.items.wrapper.InvWrapper(pair);
        assert MaterialExchange.matchesStorage(front, back, doubleChest);
        assert !MaterialExchange.matchesStorage(front, null, doubleChest);
        assert !MaterialExchange.matchesStorage(front, back, tool);
        assert !MaterialExchange.matchesStorage(front, back, new net.neoforged.neoforge.items.wrapper.CombinedInvWrapper(doubleChest));
        assert MaterialExchange.matchesStorage(back, null, new net.neoforged.neoforge.items.wrapper.InvWrapper(back));
        var barrel = new net.minecraft.world.level.block.entity.BarrelBlockEntity(BlockPos.ZERO, Blocks.BARREL.defaultBlockState());
        assert MaterialExchange.matchesStorage(barrel, null, new net.neoforged.neoforge.items.wrapper.InvWrapper(barrel));
        var full = new Probe(new ItemStack(Items.DIRT, 2), new ItemStack(Items.DIRT));
        var swap = Map.of(key, -1L, new FactoryMaterials.Key(new ItemStack(Items.DIRT)), 1L);
        assert MaterialExchange.inspect(swap, List.of(full)).failure().isEmpty();
        full.checking = false;
        assert MaterialExchange.settle(swap, () -> List.of(full)).isEmpty();
        assert full.getStackInSlot(0).getCount() == 2 && full.getStackInSlot(1).is(Items.STONE);
        try {
            MaterialExchange.checkStorage(front, p -> null);
            throw new AssertionError("Inspected a partially loaded chest");
        } catch (MaterialExchange.UnopenedStorage expected) { }
        System.out.println("PASS: toolbox excluded before scanning, unloaded half and unopened loot containers untouched");
    }

    private static void codec(RegistryAccess registries, MaterialPlan plan) {
        var buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), registries, ConnectionType.NEOFORGE);
        try {
            MaterialPlan.CODEC.encode(buf, plan);
            assert buf.readableBytes() <= 3 + 10 * plan.lines().size(); // single-byte test counts; no tags or names
            assert MaterialPlan.CODEC.decode(buf).equals(plan) && !buf.isReadable();
            buf.writeByte(0).writeBoolean(false);
            buf.writeVarInt(MaterialPlan.MAX_LINES + 1);
            try { MaterialPlan.CODEC.decode(buf); throw new AssertionError("Excess plan rows"); }
            catch (IllegalArgumentException expected) { }
            buf.writeByte(0).writeBoolean(false);
            buf.writeVarInt(1).writeVarInt(Item.getId(Items.STONE)).writeVarInt(1).writeVarInt(1)
                    .writeVarInt(2).writeVarInt(0).writeVarInt(0);
            try { MaterialPlan.CODEC.decode(buf); throw new AssertionError("Missing more than requested"); }
            catch (IllegalArgumentException expected) { }
        } finally { buf.release(); }
    }
}
