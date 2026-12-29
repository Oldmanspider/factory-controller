package dev.factorycontroller;

import java.util.List;
import java.util.UUID;

import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock.PanelSlot;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition;
import io.netty.buffer.Unpooled;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.neoforged.neoforge.items.ItemStackHandler;

final class EditorProtocolCheck {
    private static final FactoryPanelPosition OUTPUT = new FactoryPanelPosition(BlockPos.ZERO, PanelSlot.BOTTOM_LEFT);
    private static final FactoryPanelPosition SOURCE = new FactoryPanelPosition(BlockPos.ZERO.east(), PanelSlot.TOP_RIGHT);

    static void run(RegistryAccess registries, Item paper) {
        var buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), registries);
        try {
            var key = new AddressQuery(8, 4, 23, OUTPUT, UUID.randomUUID());
            AddressQuery.CODEC.encode(buf, key);
            assert key.equals(AddressQuery.CODEC.decode(buf)) && !buf.isReadable();
            var inbox = new AddressQuery.Inbox();
            inbox.begin(key);
            for (var stale : List.of(new AddressQuery(8,4,23,OUTPUT,UUID.randomUUID()),
                    new AddressQuery(8,4,23,SOURCE,key.nonce()), new AddressQuery(8,5,23,OUTPUT,key.nonce()),
                    new AddressQuery(9,4,23,OUTPUT,key.nonce()), new AddressQuery(8,4,22,OUTPUT,key.nonce())))
                inbox.accept(new AddressQuery.Reply(stale, "错站"));
            assert inbox.reply() == null;
            for (String value : new String[]{null, "", "站".repeat(25)}) {
                inbox.begin(key);
                var response = new AddressQuery.Reply(key,value);
                AddressQuery.Reply.CODEC.encode(buf,response);
                assert buf.readableBytes() < 128;
                inbox.accept(AddressQuery.Reply.CODEC.decode(buf));
                inbox.accept(new AddressQuery.Reply(key,"duplicate"));
                assert response.equals(inbox.reply()) && !buf.isReadable();
                inbox.cancel(); inbox.accept(response); assert inbox.reply() == null;
            }
            var config = new PanelForm(PanelForm.Operation.SAVE, 2, -1, List.of(), List.of(), false, false);
            assert key.change("旧站", "旧站", null, null) == null;
            assert key.change("旧站", "", null, null).kind() == GaugeAction.Kind.ADDRESS;
            assert key.change("旧站", "旧站", config, null).addressOr("保留").equals("保留");
            assert key.change("旧站", "新站", config, null).addressOr("保留").equals("新站");
            var clear = key.change("旧站", "", config, null);
            var submit = new AddressQuery.Submit(key.nonce(), clear);
            AddressQuery.Submit.CODEC.encode(buf, submit);
            assert key.matches(AddressQuery.Submit.CODEC.decode(buf)) && !buf.isReadable();
            assert !key.matches(new AddressQuery.Submit(UUID.randomUUID(), clear));
            assert !new AddressQuery(8,4,23,SOURCE,key.nonce()).matches(submit);
            assert !new AddressQuery(8,4,24,OUTPUT,key.nonce()).matches(submit);
            GaugeAction.CODEC.encode(buf, clear);
            assert GaugeAction.CODEC.decode(buf).addressOr("保留").isEmpty() && !buf.isReadable();
            try { new AddressQuery.Reply(key,"x".repeat(26)); throw new AssertionError(); }
            catch (IllegalArgumentException expected) { }
            System.out.println("PASS: private slot reply binding, cancellation, denial vs empty, unchanged/set/clear wire");
            try {
                new GaugeAction(8, 4, 23, GaugeAction.Kind.SETTINGS, OUTPUT, SOURCE, 1, -1, "");
                throw new AssertionError("cross-slot slider");
            } catch (IllegalArgumentException expected) { }
            for (var kind : GaugeAction.Kind.values()) {
                var from = switch (kind) {
                    case CLEAR_PROMISES, NATIVE, SETTINGS -> OUTPUT;
                    default -> SOURCE;
                };
                var request = new GaugeAction(8, 4, 23, kind, OUTPUT, from, switch (kind) {
                    case OUTPUT, CONNECT -> 64;
                    case UNIT, MODE, CHANNEL -> 1;
                    case TARGET -> 100;
                    default -> 0;
                }, kind == GaugeAction.Kind.CHANNEL ? 8 : -1, kind == GaugeAction.Kind.ADDRESS ? "装配工厂 8" : "",
                        kind == GaugeAction.Kind.CONFIGURE ? new PanelForm(PanelForm.Operation.SAVE, 2, 30,
                                List.of(new PanelForm.Input(SOURCE, 64)), List.of(), true, false) : null,
                        kind == GaugeAction.Kind.NATIVE ? new NativeIntent(NativeFrame.Type.LED, new byte[]{3,0,0}) : null);
                GaugeAction.CODEC.encode(buf, request);
                assert buf.readableBytes() < 128 && request.equals(GaugeAction.CODEC.decode(buf)) && !buf.isReadable();
            }
            for (int side = 3; side <= 9; side++) {
                var cells = new java.util.ArrayList<>(java.util.Collections.nCopies(side * side, -1));
                cells.set(cells.size() - 1, 0);
                var recipe = new PanelForm(PanelForm.Operation.SAVE, 1, -1, List.of(new PanelForm.Input(SOURCE, 1)), cells, false, false);
                recipe.write(buf);
                assert recipe.equals(PanelForm.read(buf)) && !buf.isReadable();
            }
            var resource = new PanelForm(PanelForm.Operation.SAVE, 1000, -1, List.of(new PanelForm.Input(SOURCE, 12000)),
                    List.of(), false, false, new FluidSettings(FluidSettings.MAX, 500, -1, 1250, true));
            resource.write(buf);
            assert resource.equals(PanelForm.read(buf)) && !buf.isReadable();
            for (int value : new int[] {-1, FluidSettings.MAX + 1}) {
                try { new FluidSettings(value, 0, 0, 0, false); throw new AssertionError("Invalid target"); }
                catch (AddonPanels.Unsupported expected) { }
            }
            try {
                new PanelForm(PanelForm.Operation.SAVE, 1000, 0, List.of(), List.of(), true, false, resource.fluid());
                throw new AssertionError("Fluid demand mode");
            } catch (IllegalArgumentException expected) { }
            System.out.println("PASS: typed fluid form wire, large batches, sentinel and bounds");
            invalid(GaugeAction.Kind.FILTER, 0, 9, "");
            invalid(GaugeAction.Kind.CONFIGURE, 0, -1, "");
            invalid(GaugeAction.Kind.CHANNEL, 2, 1, "");
            invalid(GaugeAction.Kind.TARGET, 101, 0, "");
            invalid(GaugeAction.Kind.TARGET, -1, 0, "");
            invalid(GaugeAction.Kind.CONNECT, 0, 0, "");
            invalid(GaugeAction.Kind.CONNECT, 65, 0, "");
            invalid(GaugeAction.Kind.ADDRESS, 0, 0, "line\n2");
            invalid(GaugeAction.Kind.ADDRESS, 0, 0, "x".repeat(26));
            invalid(GaugeAction.Kind.LINK, 0, 0, "unexpected");
            var plan = new LayoutAction.Plan(8, 4, 23, MaterialPlan.error("storage_error"));
            var progress = new LayoutAction.Progress(8, 4, 12, 99);
            LayoutAction.Progress.CODEC.encode(buf, progress);
            assert progress.equals(LayoutAction.Progress.CODEC.decode(buf)) && !buf.isReadable();
            LayoutAction.Plan.CODEC.encode(buf, plan);
            var reply = LayoutAction.Plan.CODEC.decode(buf);
            assert reply.menuId() == 8 && reply.revision() == 4 && reply.ticket() == 23;
            assert reply.data().failure().equals("storage_error") && !reply.data().ready() && !buf.isReadable();
        } finally { buf.release(); }
        for (int width : new int[] { 300, 320, 520, 1920 }) {
            assert ImportDialog.hit(width, 240, width / 2, 228) == LayoutAction.Kind.IMPORT;
            assert ImportDialog.hit(width, 240, width / 2 - 100, 228) == LayoutAction.Kind.CANCEL;
            assert ImportDialog.hit(width, 240, width / 2 + 100, 228) == LayoutAction.Kind.CONFIRM;
            assert ImportDialog.hit(width, 240, width / 2 + 100, 217) == null;
        }
        System.out.println("PASS: bounded gauge actions, UTF-8 addresses, quote packet and modal hit targets");

        var host = new TestHost();
        var frequency = UUID.randomUUID();
        var book = new LayoutBook(host, frequency, () -> {});
        var row = new LayoutBook.Layout();
        row.setStackInSlot(0, new ItemStack(paper));
        book.keep(row);
        var chest = new ItemStackHandler(1);
        chest.setStackInSlot(0, new ItemStack(Items.STONE));
        var original = row.world();
        var candidate = stage(host, frequency);
        long version = row.contentVersion();
        try (var request = new ImportQuote(row, candidate, 5, 100)) {
            assert request.valid(100) && !request.valid(1300);
            assert request.confirm(book, 6, version, 110, () -> List.of(chest)).equals("changed");
            assert request.confirm(book, 5, version + 1, 110, () -> List.of(chest)).equals("changed");
            assert row.world() == original && chest.getStackInSlot(0).getCount() == 1;
            row.extractItem(0, 1, false);
            row.setStackInSlot(0, new ItemStack(paper));
            assert !request.valid(110);
            assert request.confirm(book, 5, version, 110, () -> List.of(chest)).equals("changed");
        }
        assert candidate.isClosed() && !original.isClosed();
        var removed = stage(host, frequency);
        var plan = MaterialPlan.inspect(original, removed, List.of(chest));
        assert plan.ready() && chest.getStackInSlot(0).getCount() == 1;
        var pricing = removed.scan(false);
        try { pricing.bill(removed); throw new AssertionError("unprocessed draft"); }
        catch (IllegalStateException expected) { }
        pricing.runBatch();
        assert MaterialPlan.inspect(original, pricing.bill(removed), () -> List.of(chest)).equals(plan);
        try (var request = new ImportQuote(row, removed, 7, 200, pricing)) {
            chest.extractItem(0, 1, false);
            assert request.confirm(book, 7, row.contentVersion(), 201, () -> List.of(chest)).equals("missing_materials");
            assert row.world() == original && !request.valid(202);
        }
        assert removed.isClosed();
        var accepted = stage(host, frequency);
        chest.setStackInSlot(0, new ItemStack(Items.STONE));
        var stale = stage(host, frequency);
        var old = stale.scan(false);
        old.runBatch();
        try (var request = new ImportQuote(row, stale, 9, 290, old)) {
            assert stale.setBlock(BlockPos.ZERO.east(), Blocks.STONE.defaultBlockState());
            assert !request.valid(291);
            assert request.confirm(book, 9, row.contentVersion(), 291, () -> List.of(chest)).equals("changed");
            assert chest.getStackInSlot(0).getCount() == 1;
        }
        var finalPrice = accepted.scan(false);
        finalPrice.runBatch();
        try (var request = new ImportQuote(row, accepted, 8, 300, finalPrice)) {
            assert request.confirm(book, 8, row.contentVersion(), 301, () -> List.of(chest)).isEmpty();
            assert chest.getStackInSlot(0).isEmpty() && row.world() == accepted && original.isClosed();
            assert request.confirm(book, 8, row.contentVersion(), 302, () -> List.of(chest)).equals("changed");
        }
        assert !accepted.isClosed() && accepted.published();
        assert accepted.materials.request(accepted, new FactoryWork()) == null;
        System.out.println("PASS: incomplete or revised draft refused; server bill reused, live stock rechecked");
        book.releaseWorlds();
        System.out.println("PASS: quote expiry, stale paper and ticket, inventory changed after review, exactly-once commit");
    }

    private static FactoryWorld stage(TestHost host, UUID frequency) {
        var world = new FactoryWorld(host, frequency);
        assert world.setBlock(BlockPos.ZERO, Blocks.STONE.defaultBlockState());
        return world;
    }

    private static void invalid(GaugeAction.Kind kind, int value, int hotbar, String text) {
        try {
            new GaugeAction(8, 4, 23, kind, OUTPUT, SOURCE, value, hotbar, text);
            throw new AssertionError("Invalid gauge command accepted: " + kind);
        } catch (IllegalArgumentException expected) { }
    }
}
