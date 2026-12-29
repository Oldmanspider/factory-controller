package dev.factorycontroller;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock.PanelSlot;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition;
import com.simibubi.create.content.logistics.crate.BottomlessItemHandler;
import io.netty.buffer.Unpooled;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.items.ItemStackHandler;

final class MaterialCheck {
    private static final BlockPos P = BlockPos.ZERO;
    private static final BlockState AIR = Blocks.AIR.defaultBlockState(), STONE = Blocks.STONE.defaultBlockState();

    private static FactoryWorld build(Level host, UUID frequency, BlockState... blocks) {
        var world = new FactoryWorld(host, frequency);
        for (int i = 0; i < blocks.length; i++) assert world.setBlock(P.east(i), blocks[i]);
        return world;
    }

    // Existing worlds bypass schematic admission. Their old fluid cells cannot mint receipts.
    private static void legacyNoItemStates(TestHost host, UUID frequency, RegistryAccess registries, Item paper) {
        var book = new LayoutBook(host, frequency, () -> {});
        var row = new LayoutBook.Layout();
        row.setStackInSlot(0, new ItemStack(paper));
        book.keep(row);
        var water = Blocks.WATER.defaultBlockState();
        var lava = Blocks.LAVA.defaultBlockState();
        var mixed = build(host, frequency, water, STONE, lava);
        var stock = new ItemStackHandler(1);
        var quote = MaterialPlan.inspect(row.world(), mixed, () -> List.of(stock));
        assert quote.failure().equals("missing_materials") && quote.lines().size() == 1;
        assert quote.lines().getFirst().item() == Items.STONE && quote.lines().getFirst().missing() == 1;
        stock.setStackInSlot(0, new ItemStack(Items.STONE));
        assert book.install(row, mixed, () -> List.of(stock)).isEmpty() && stock.getStackInSlot(0).isEmpty();
        var restored = new FactoryWorld(host, frequency, mixed.save(registries), registries);
        assert restored.getBlockState(P) == water && restored.getBlockState(P.east(2)) == lava;
        assert restored.materials.receiptCount() == 1 && restored.materials.contains(P.east());
        assert restored.materials.difference(null, null).equals(Map.of(new FactoryMaterials.Key(new ItemStack(Items.STONE)), -1L));
        restored.release();
        var liquids = build(host, frequency, water, lava);
        assert book.install(row, liquids, () -> List.of(stock)).isEmpty();
        assert stock.getStackInSlot(0).is(Items.STONE) && stock.getStackInSlot(0).getCount() == 1;
        assert liquids.materials.empty() && liquids.positions().size() == 2;
        assert book.remove(row, () -> { throw new AssertionError("No refund for fluids"); }, stack -> {}).isEmpty();
    }

    private static void buildSelection(RegistryAccess registries) {
        var inv = new Inventory(null);
        var backpack = MaterialExchange.backpack(inv);
        inv.selected = 7;
        inv.setItem(0, new ItemStack(Items.STONE, 64));
        inv.setItem(9, new ItemStack(Items.STONE, 64));
        inv.setItem(35, new ItemStack(Items.STONE, 32));
        var named = new ItemStack(Items.STONE, 16);
        named.set(DataComponents.CUSTOM_NAME, Component.literal("Protected"));
        inv.setItem(11, named);
        inv.setItem(36, new ItemStack(Items.STONE));
        inv.setItem(40, new ItemStack(Items.STONE));
        var choice = BuildSelection.pick(inv, 9);
        assert choice.equals(new BuildSelection(Items.STONE, 9, 160));
        assert BuildSelection.pick(inv, 35).slot() == 35 && BuildSelection.pick(inv, 0).count() == 160;
        assert inv.selected == 7 && inv.getItem(9).getCount() == 64;
        for (int invalid : new int[] {-1, 10, 11, 36, 40, 255}) {
            assert BuildSelection.pick(inv, invalid).empty();
            assert BuildSelection.resolve(inv, invalid, Items.STONE) == null;
        }
        for (var item : List.of(Items.APPLE, Items.RED_BED, Items.OAK_DOOR, Items.STRUCTURE_VOID))
            assert !BuildSelection.selectable(new ItemStack(item));
        assert BuildSelection.resolve(inv, choice.slot(), choice.item()) == STONE;
        assert BuildSelection.resolve(inv, choice.slot(), Items.DIRT) == null;
        var key = new FactoryMaterials.Key(new ItemStack(Items.STONE));
        assert MaterialExchange.settle(Map.of(key, 128L), () -> List.of(backpack)).isEmpty();
        assert inv.getItem(0).isEmpty() && inv.getItem(9).isEmpty();
        assert BuildSelection.resolve(inv, choice.slot(), choice.item()) == null;
        inv.setItem(9, new ItemStack(Items.DIRT));
        assert BuildSelection.resolve(inv, choice.slot(), choice.item()) == null;
        choice = choice.refresh(inv);
        assert choice.equals(new BuildSelection(Items.STONE, 35, 32));
        assert BuildSelection.resolve(inv, choice.slot(), choice.item()) == STONE;
        assert MaterialExchange.settle(Map.of(key, 32L), () -> List.of(backpack)).isEmpty();
        assert choice.refresh(inv).empty() && inv.selected == 7;
        assert inv.getItem(11) == named && named.getCount() == 16;
        assert inv.getItem(36).is(Items.STONE) && inv.getItem(40).is(Items.STONE);

        var buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), registries);
        try {
            for (var tool : LayoutAction.Tool.values()) {
                var selected = tool == LayoutAction.Tool.REMOVE ? BuildSelection.EMPTY : choice;
                var edit = new LayoutAction.BlockEdit(1, 2, 3L, P, Direction.EAST, tool, selected.slot(), selected.item(), new Vec3(1, .25, .75));
                LayoutAction.BlockEdit.CODEC.encode(buf, edit);
                assert LayoutAction.BlockEdit.CODEC.decode(buf).equals(edit) && !buf.isReadable();
            }
            for (var invalid : List.of(new Vec3(Double.NaN, 0, 0), new Vec3(0, 0, Double.POSITIVE_INFINITY),
                    new Vec3(-.01, .5, .5), new Vec3(.5, .5, 1.01))) {
                try {
                    new LayoutAction.BlockEdit(1, 2, 3, P, Direction.UP, LayoutAction.Tool.REMOVE, 0, Items.AIR, invalid);
                    throw new AssertionError("Accepted non-local or non-finite panel hit");
                } catch (IllegalArgumentException expected) { }
            }
            for (var invalid : new int[][] {{36, Item.getId(Items.STONE)}, {0, Item.getId(Items.APPLE)},
                    {0, Item.getId(Items.AIR)}, {0, Integer.MAX_VALUE}}) {
                buf.clear();
                buf.writeVarInt(1).writeVarInt(2).writeVarLong(3).writeBlockPos(P);
                buf.writeEnum(Direction.EAST).writeEnum(LayoutAction.Tool.PLACE).writeByte(invalid[0]);
                buf.writeVarInt(invalid[1]);
                buf.writeVec3(Vec3.atCenterOf(P));
                try { LayoutAction.BlockEdit.CODEC.decode(buf); throw new AssertionError("Invalid build intent accepted"); }
                catch (IllegalArgumentException expected) { }
            }
        } finally { buf.release(); }
    }

    private static void addonPlacement(RegistryAccess registries, Item paper) {
        var host = new TestHost();
        UUID layout = UUID.randomUUID(), other = UUID.randomUUID();
        var book = new LayoutBook(host, layout, () -> {});
        var row = new LayoutBook.Layout();
        row.setStackInSlot(0, new ItemStack(paper));
        book.keep(row);
        var inv = new Inventory(null);
        var item = FactoryWorldCheck.addonItem;
        var plain = new ItemStack(item);
        var tuned = plain.copy();
        var tag = new CompoundTag();
        tag.putUUID("Freq", other);
        net.minecraft.world.item.BlockItem.setBlockEntityData(tuned, ((FactoryPanelBlock) item.getBlock()).getBlockEntityType(), tag);
        var legacy = new CompoundTag();
        MaterialLedger.Receipt.of(java.util.Map.of(new FactoryMaterials.Key(tuned), 1), 1).save(legacy, registries);
        var migrated = MaterialLedger.Receipt.read(legacy, registries);
        assert ItemStack.matches(migrated.panels(1).get(1).stack(), plain);
        var clean = new CompoundTag();
        migrated.save(clean, registries);
        assert !clean.toString().contains("Freq");
        inv.setItem(12, plain.copy());
        var bag = MaterialExchange.backpack(inv);
        var state = BuildSelection.resolve(inv, 12, item);
        assert state != null;
        var result = book.editBlock(row, P, state, bag, registries);
        inv.setItem(15, tuned.copy());
        boolean selectable = !BuildSelection.pick(inv, 15).empty();
        assert result.isEmpty() && selectable : "addon placement=" + result + "; tuned selectable=" + selectable;
        assert inv.getItem(12).isEmpty();
        assert book.editBlock(row, P, AIR, bag, registries).isEmpty();
        assert ItemStack.matches(inv.getItem(0), plain);
        var invalid = tuned.copy();
        inv.setItem(0, ItemStack.EMPTY);
        inv.setItem(14, tuned.copyWithCount(2));
        assert book.editBlock(row, P, state, bag, registries).isEmpty();
        assert ItemStack.matches(inv.getItem(14), tuned) && ItemStack.matches(inv.getItem(15), tuned);
        assert book.editBlock(row, P, AIR, bag, registries).isEmpty();
        assert ItemStack.matches(inv.getItem(0), plain) && ItemStack.matches(inv.getItem(14), tuned);
        inv.setItem(14, ItemStack.EMPTY);
        invalid.set(DataComponents.CUSTOM_NAME, Component.literal("protected"));
        var extra = tag.copy();
        extra.putString("Inventory", "not tuning");
        var protectedStack = plain.copy();
        protectedStack.set(DataComponents.BLOCK_ENTITY_DATA, net.minecraft.world.item.component.CustomData.of(extra));
        assert !BuildSelection.selectable(protectedStack);
        extra.remove("Inventory");
        extra.putString("id", "minecraft:chest");
        protectedStack.set(DataComponents.BLOCK_ENTITY_DATA, net.minecraft.world.item.component.CustomData.of(extra));
        assert !BuildSelection.selectable(protectedStack);
        inv.setItem(16, invalid);
        assert BuildSelection.pick(inv, 15).refresh(inv).count() == 2 && !BuildSelection.selectable(invalid);
        inv.setItem(12, new ItemStack(Items.STONE));
        assert book.editBlock(row, P, STONE, bag, registries).isEmpty();
        var hits = List.of(new Vec3(.75, 1, .25), new Vec3(.25, 1, .75), new Vec3(.25, 1, .25), new Vec3(.75, 1, .75));
        var another = plain.copy();
        var more = new CompoundTag();
        more.putUUID("Freq", UUID.randomUUID());
        net.minecraft.world.item.BlockItem.setBlockEntityData(another, ((FactoryPanelBlock) item.getBlock()).getBlockEntityType(), more);
        var payments = List.of(tuned, plain, another, plain);
        for (int i = 0; i < 4; i++) {
            if (i >= 2) inv.setItem(15, payments.get(i).copy());
            var hit = hits.get(i);
            var intent = new LayoutAction.BlockEdit(1, 2, row.contentVersion(), i == 0 ? P : P.above(), Direction.UP,
                    LayoutAction.Tool.PLACE, i == 1 ? 0 : 15, item, hit);
            String failure = book.build(row, intent, inv, registries);
            assert failure.isEmpty() : failure;
            var board = row.world().boardAt(P.above());
            assert board != null && board.activePanels() == i + 1 && row.world().positions().size() == 2;
            var slot = FactoryPanelBlock.getTargetedSlot(P.above(), board.getBlockState(), hit);
            assert board.panels.get(slot).isActive() && layout.equals(board.panels.get(slot).network);
            assert inv.getItem(intent.slot()).isEmpty() && inv.getItem(16) == invalid;
            if (i == 0) {
                var empty = new LayoutAction.BlockEdit(1, 2, row.contentVersion(), P.above(), Direction.UP,
                        LayoutAction.Tool.REMOVE, 0, Items.AIR, hits.get(1));
                assert book.build(row, empty, inv, registries).equals("slot_empty") && board.activePanels() == 1;
                var repeat = new LayoutAction.BlockEdit(1, 2, row.contentVersion(), P.above(), Direction.UP,
                        LayoutAction.Tool.PLACE, 0, item, hit);
                assert book.build(row, repeat, inv, registries).equals("slot_occupied") && !inv.getItem(0).isEmpty();
            }
        }
        assert row.world().materialChecklist().getRequiredAmount(item) == 4;
        var saved = new CompoundTag();
        book.write(saved, registries);
        book.releaseWorlds();
        book = new LayoutBook(host, layout, () -> {});
        book.append(saved, registries, false);
        row = book.entries().getFirst();
        for (int i : new int[]{2, 3, 1, 0}) {
            var intent = new LayoutAction.BlockEdit(1, 2, row.contentVersion(), P.above(), Direction.UP,
                    LayoutAction.Tool.REMOVE, 0, Items.AIR, hits.get(i));
            if (i == 2) {
                for (int s = 0; s < Inventory.INVENTORY_SIZE; s++) inv.setItem(s, new ItemStack(Items.STONE, 64));
                var unchanged = row.world();
                assert book.build(row, intent, inv, registries).equals("player_full") && unchanged == row.world();
                assert unchanged.boardAt(P.above()).activePanels() == 4;
                inv.setItem(0, ItemStack.EMPTY);
            }
            String failure = book.build(row, intent, inv, registries);
            assert failure.isEmpty() : failure;
            assert ItemStack.matches(inv.getItem(0), plain);
            inv.setItem(0, ItemStack.EMPTY);
        }
        assert row.world().getBlockState(P.above()).isAir() && row.world().getBlockState(P) == STONE;
        book.releaseWorlds();
        System.out.println("PASS: tuned gauge debit, intact remainder, four-slot placement, reload and untuned refunds");
    }

    static void run(RegistryAccess registries, Item paper, BlockState gauge) {
        addonPlacement(registries, paper);
        buildSelection(registries);
        var frequency = UUID.randomUUID();
        var host = new TestHost();
        legacyNoItemStates(host, frequency, registries, paper);
        var book = new LayoutBook(host, frequency, () -> {});
        var row = new LayoutBook.Layout();
        row.setStackInSlot(0, new ItemStack(paper));
        book.keep(row);
        var slab = Blocks.STONE_SLAB.defaultBlockState().setValue(BlockStateProperties.SLAB_TYPE, SlabType.DOUBLE);
        var door = Blocks.OAK_DOOR.defaultBlockState();
        var special = build(host, frequency, slab, door, gauge);
        assert special.setBlock(P.east().above(), door.setValue(BlockStateProperties.DOUBLE_BLOCK_HALF, DoubleBlockHalf.UPPER));
        for (var slot : PanelSlot.values()) assert special.enablePanel(new FactoryPanelPosition(P.east(2), slot));
        var checklist = special.materialChecklist();
        assert checklist.getRequiredAmount(Items.COMPARATOR) == 4 && checklist.getRequiredAmount(Items.STONE_SLAB) == 2;
        assert checklist.getRequiredAmount(Items.OAK_DOOR) == 1;
        special.release();

        var a = new ItemStackHandler(2);
        var b = new ItemStackHandler(1);
        a.setStackInSlot(0, new ItemStack(Items.STONE));
        var named = new ItemStack(Items.STONE);
        named.set(DataComponents.CUSTOM_NAME, Component.literal("Do not consume"));
        a.setStackInSlot(1, named);
        var first = row.world();
        var infinite = new BottomlessItemHandler(() -> new ItemStack(Items.STONE));
        assert book.install(row, build(host, frequency, STONE), () -> List.of(infinite)).equals("missing_materials");
        var failed = build(host, frequency, STONE, STONE);
        assert book.install(row, failed, () -> List.of(a, a)).equals("missing_materials");
        assert failed.isClosed() && row.world() == first && a.getStackInSlot(0).getCount() == 1;
        b.setStackInSlot(0, new ItemStack(Items.STONE));
        var paid = build(host, frequency, STONE, STONE);
        assert book.install(row, paid, () -> List.of(a, b)).isEmpty();
        assert first.isClosed() && !paid.removeBlock(P) && paid.getBlockState(P) == STONE && !paid.setBlock(P.west(), STONE);
        assert a.getStackInSlot(0).isEmpty() && b.getStackInSlot(0).isEmpty() && a.getStackInSlot(1) == named;
        assert book.install(row, build(host, frequency, STONE, STONE), () -> { throw new AssertionError("Double charge"); }).isEmpty();
        assert paid.isClosed();
        var view = FactorySnapshot.capture(row.world(), true);
        assert view.materials().equals(List.of(new FactorySnapshot.Material(Items.STONE, 2, 2)));
        var buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), registries);
        try {
            var packet = new FactorySnapshot.Update(1, 2, true, view);
            FactorySnapshot.Update.CODEC.encode(buf, packet);
            var decoded = FactorySnapshot.Update.CODEC.decode(buf);
            assert decoded.equals(packet) && !buf.isReadable() : packet + " decoded as " + decoded;
            assert new FactorySnapshot.Update(1, 2, false, SnapshotDelta.between(view, FactorySnapshot.capture(row.world(), false)))
                    .merge(view).materials().equals(view.materials());
        } finally { buf.release(); }

        // Swap two paid stones for a stone and a dirt. The debit frees exactly the slot needed for the refund.
        var dirt = Blocks.DIRT.defaultBlockState();
        b.setStackInSlot(0, new ItemStack(Items.DIRT, 2));
        var previous = row.world();
        assert book.install(row, build(host, frequency, STONE, dirt), () -> List.of(b)).equals("no_space");
        assert b.getStackInSlot(0).getCount() == 2 && row.world() == previous;
        b.setStackInSlot(0, new ItemStack(Items.DIRT));
        assert book.install(row, build(host, frequency, STONE, dirt), () -> List.of(b)).isEmpty();
        assert b.getStackInSlot(0).is(Items.STONE) && b.getStackInSlot(0).getCount() == 1;
        System.out.println("PASS: native material counts, split payment, exact components, replacement delta and full-vs-status codec");

        var backpack = new ItemStackHandler(1);
        backpack.setStackInSlot(0, new ItemStack(Items.APPLE, 64));
        var untouched = row.world();
        assert book.editBlock(row, P, AIR, backpack, registries).equals("player_full");
        assert book.editBlock(row, P.above(), STONE, backpack, registries).equals("player_missing");
        assert row.world() == untouched && backpack.getStackInSlot(0).getCount() == 64;
        backpack.setStackInSlot(0, ItemStack.EMPTY);
        assert book.editBlock(row, P, AIR, backpack, registries).isEmpty();
        assert backpack.getStackInSlot(0).is(Items.STONE) && row.world().getBlockState(P).isAir();
        assert row.world().materialChecklist().getRequiredAmount(Items.STONE) == 0;
        assert book.editBlock(row, P.above(), STONE, backpack, registries).isEmpty();
        assert backpack.getStackInSlot(0).isEmpty() && row.world().materialChecklist().getRequiredAmount(Items.STONE) == 1;
        backpack.setStackInSlot(0, new ItemStack(Items.COMPARATOR));
        assert book.editBlock(row, P.above(), gauge, backpack, registries).isEmpty();
        assert row.world().boardAt(P.above()).activePanels() == 1 && backpack.getStackInSlot(0).is(Items.STONE);
        var tag = new CompoundTag();
        book.write(tag, registries);
        var bad = tag.copy().getList("FactoryLayouts", Tag.TAG_COMPOUND).getCompound(0).getCompound("World");
        bad.getList("Blocks", Tag.TAG_COMPOUND).getCompound(0).getList("PaidMaterials", Tag.TAG_COMPOUND)
                .getCompound(0).putInt("count", -1);
        try { new FactoryWorld(host, frequency, bad, registries); throw new AssertionError("Broken receipt accepted"); }
        catch (IllegalArgumentException expected) { }
        book.releaseWorlds();
        var reload = new LayoutBook(host, frequency, () -> {});
        reload.append(tag, registries, false);
        var restored = reload.entries().getFirst();
        var refunds = new ArrayList<ItemStack>();
        var single = new ItemStackHandler(1);
        var saved = restored.world();
        saved.start(Level.OVERWORLD, P);
        assert reload.remove(restored, () -> List.of(single), refunds::add).equals("no_space");
        assert single.getStackInSlot(0).isEmpty() && refunds.isEmpty() && saved.running() && reload.size() == 1;
        assert restored.getStackInSlot(0).is(paper) && restored.world() == saved;
        // Simulate a handler changing its answer after a successful simulation. Roll back earlier writes.
        var refuses = new ItemStackHandler(2) {
            @Override public ItemStack insertItem(int index, ItemStack stack, boolean simulate) {
                return index == 1 && !simulate ? stack : super.insertItem(index, stack, simulate);
            }
        };
        assert !reload.remove(restored, () -> List.of(refuses), refunds::add).isEmpty();
        assert refuses.getStackInSlot(0).isEmpty() && refuses.getStackInSlot(1).isEmpty() && saved.running();
        var chest = new ItemStackHandler(2);
        assert reload.remove(restored, () -> List.of(chest), refunds::add).isEmpty();
        assert reload.remove(restored, () -> List.of(chest), refunds::add).equals("changed");
        assert saved.isClosed() && refunds.size() == 1 && refunds.getFirst().is(paper) && reload.size() == 0;
        assert java.util.Set.of(chest.getStackInSlot(0).getItem(), chest.getStackInSlot(1).getItem())
                .equals(java.util.Set.of(Items.COMPARATOR, Items.DIRT));
        assert chest.getStackInSlot(0).getCount() == 1 && chest.getStackInSlot(1).getCount() == 1;

        var draft = new LayoutBook.Layout();
        draft.setStackInSlot(0, new ItemStack(paper));
        reload.keep(draft);
        var inventory = new Inventory(null);
        var main = MaterialExchange.backpack(inventory);
        assert main.getSlots() == 36;
        inventory.setItem(40, new ItemStack(Items.STONE));
        assert reload.editBlock(draft, P, STONE, main, registries).equals("player_missing");
        inventory.setItem(35, new ItemStack(Items.STONE));
        assert reload.editBlock(draft, P, STONE, main, registries).isEmpty();
        assert inventory.getItem(35).isEmpty() && inventory.getItem(40).is(Items.STONE);
        for (int i = 0; i < 36; i++) inventory.setItem(i, new ItemStack(Items.APPLE, 64));
        long version = draft.contentVersion();
        assert reload.editBlock(draft, P, AIR, main, registries).equals("player_full");
        assert draft.contentVersion() == version && draft.world().getBlockState(P) == STONE;
        inventory.setItem(0, new ItemStack(Items.STONE, 63));
        assert reload.editBlock(draft, P, AIR, main, registries).isEmpty();
        assert inventory.getItem(0).getCount() == 64 && draft.world().positions().isEmpty();
        assert reload.editBlock(draft, P, STONE, main, registries).isEmpty();
        var unpaid = new CompoundTag();
        reload.write(unpaid, registries);
        unpaid.getList("FactoryLayouts", Tag.TAG_COMPOUND).getCompound(0).getCompound("World")
                .getList("Blocks", Tag.TAG_COMPOUND).getCompound(0).remove("PaidMaterials");
        reload.releaseWorlds();
        var legacyBook = new LayoutBook(host, frequency, () -> {});
        legacyBook.append(unpaid, registries, false);
        var legacy = legacyBook.entries().getFirst();
        assert FactorySnapshot.capture(legacy.world(), true).materials().getFirst().paid() == 0;
        assert legacyBook.remove(legacy, () -> { throw new AssertionError("Free legacy refund"); }, refunds::add).isEmpty();
        System.out.println("PASS: creative crate ignored, 36 main slots only, last block removed and rebuilt, paid-only legacy handling");
        System.out.println("PASS: player debit/refund, full inventory, paid reload, full chest veto, rollback, exactly-once and legacy refunds");
        packedReceipts(host, frequency, registries, gauge);
        maximumLedger(registries);
    }

    private static void packedReceipts(Level host, UUID frequency, RegistryAccess registries, BlockState gauge) {
        var world = new FactoryWorld(host, frequency);
        for (int z = -8; z <= 8; z++) for (int x = -8; x <= 8; x++) assert world.setBlock(new BlockPos(x, 0, z), STONE);
        var board = P.above();
        assert world.setBlock(board, gauge);
        var first = new FactoryPanelPosition(board, PanelSlot.values()[0]);
        var second = new FactoryPanelPosition(board, PanelSlot.values()[1]);
        assert world.enablePanel(first);
        var prior = new FactoryWorld(host, frequency, world.save(registries), registries);
        assert world.enablePanel(second);
        world.materials.record(world.price(null));
        world.materials.forget(P.west()); // legacy cell amongst paid cells
        var charge = FactoryMaterials.changeSlot(prior, world, second, ItemStack.EMPTY);
        assert charge.equals(Map.of(new FactoryMaterials.Key(new ItemStack(Items.COMPARATOR)), 1L));
        var saved = world.save(registries);
        var palette = saved.getList("PaidPalette", Tag.TAG_COMPOUND);
        assert palette.size() == 2 && saved.getList("PaidSections", Tag.TAG_COMPOUND).size() == 4;
        var restored = new FactoryWorld(host, frequency, saved, registries);
        restored.publish();
        assert !restored.materials.contains(P.west()) && restored.materials.contains(P);
        var work = new FactoryWork();
        var firstView = restored.materials.request(restored, work);
        var secondView = restored.materials.request(restored, work);
        assert firstView == secondView;
        work.tick(false);
        assert !firstView.done && firstView.percent() > 0;
        firstView.detach();
        assert !secondView.done;
        for (int n = 0; n < 10 && !secondView.done; n++) work.tick(false);
        assert secondView.done && secondView.error.isEmpty();
        secondView.detach();
        assert restored.materials.request(restored, work) == null;
        var other = new FactoryWorld(host, frequency, saved, registries);
        other.publish();
        var cancelled = other.materials.request(other, work);
        cancelled.detach();
        work.tick(true);
        var fresh = other.materials.request(other, work);
        assert fresh != null && fresh != cancelled && !fresh.done;
        other.release();
        work.tick(true);
        assert fresh.done && fresh.error.equals("changed");
        fresh.detach();
        System.out.println("PASS: two readers share one scan, late-tick progress, cancel, cache, release, legacy underpayment");
        var preview = FactoryMaterials.preview(restored);
        assert FactoryMaterials.preview(restored) == preview;
        assert preview.equals(List.of(new FactorySnapshot.Material(Items.STONE, 289, 288),
                new FactorySnapshot.Material(Items.COMPARATOR, 2, 1)));
        assert FactoryMaterials.changeSlot(restored, prior, second, ItemStack.EMPTY).equals(
                Map.of(new FactoryMaterials.Key(new ItemStack(Items.COMPARATOR)), -1L));
        assert !prior.materials.contains(board);
        var corrupted = saved.copy();
        corrupted.remove("PaidSections");
        corrupted.remove("PaidPalette");
        try { new FactoryWorld(host, frequency, corrupted, registries); throw new AssertionError("Missing paid sections"); }
        catch (IllegalArgumentException expected) { }
        corrupted = saved.copy();
        corrupted.getList("PaidSections", Tag.TAG_COMPOUND).getCompound(0).putIntArray("Ids", new int[] { 3 });
        try { new FactoryWorld(host, frequency, corrupted, registries); throw new AssertionError("Unknown receipt ID"); }
        catch (IllegalArgumentException expected) { }
        var orphan = saved.copy();
        orphan.getList("PaidSections", Tag.TAG_COMPOUND).getCompound(0).putLong("Origin", P.above(32).asLong());
        try { new FactoryWorld(host, frequency, orphan, registries); throw new AssertionError("Receipt without a block"); }
        catch (IllegalArgumentException expected) { }
        world.release();
        prior.release();
        restored.release();
        System.out.println("PASS: packed receipts preserve unpaid cells and mixed gauge slots; orphan and invalid IDs rejected");
    }

    private static void maximumLedger(RegistryAccess registries) {
        var key = new FactoryMaterials.Key(new ItemStack(Items.STONE));
        int perCell = 64 * 99;
        var receipt = MaterialLedger.Receipt.of(Map.of(key, perCell), 0);
        var ledger = new MaterialLedger();
        var pos = new BlockPos.MutableBlockPos();
        for (int y = 0; y < 128; y++) for (int z = 0; z < 128; z++) for (int x = 0; x < 128; x++)
            ledger.put(pos.set(x, y, z), receipt);
        var materials = new FactoryMaterials();
        var bill = new FactoryMaterials.Bill(ledger, null);
        assert ledger.totals().equals(Map.of(Items.STONE, MaterialPlan.MAX_COUNT));
        assert materials.difference(bill, null).equals(Map.of(key, MaterialPlan.MAX_COUNT));
        materials.record(bill);
        assert materials.difference(bill, null).isEmpty();
        assert materials.difference(null, null).equals(Map.of(key, -MaterialPlan.MAX_COUNT));
        var clone = new FactoryMaterials();
        clone.copyFrom(materials);
        clone.forget(P);
        assert materials.contains(P) && !clone.contains(P) && clone.contains(P.east());
        assert clone.difference(bill, null).equals(Map.of(key, (long) perCell));
        assert clone.difference(null, P).isEmpty() && materials.difference(null, P).equals(Map.of(key, -(long) perCell));
        var saved = new CompoundTag();
        materials.save(saved, registries);
        var palette = saved.getList("PaidPalette", Tag.TAG_COMPOUND);
        assert palette.size() == 1 && MaterialLedger.Receipt.read(palette.getCompound(0), registries).equals(receipt);
        var sections = saved.getList("PaidSections", Tag.TAG_COMPOUND);
        assert sections.size() == 512;
        for (int i = 0; i < sections.size(); i++) assert sections.getCompound(i).getIntArray("Ids").length == 1;
        System.out.println("PASS: 128³ receipts, one palette entry, 512 homogeneous pages, long refunds and isolated edits");
    }
}
