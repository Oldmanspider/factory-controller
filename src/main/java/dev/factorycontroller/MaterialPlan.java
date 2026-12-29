package dev.factorycontroller;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import dev.factorycontroller.FactoryMaterials.Key;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.neoforged.neoforge.items.IItemHandler;

/** A snapshot of a proposed exchange, never a reservation or authority to spend. */
record MaterialPlan(String failure, boolean conditional, List<Line> lines) {
    private static final List<String> RESULTS = List.of("", "missing_materials", "no_space", "storage_error",
            "unsupported_material", "too_large");
    static final int MAX_LINES = 16_384; // Independent of geometry. At most 491,525 bytes including header.
    static final long MAX_COUNT = (long) FactoryImporter.MAX_BLOCKS * MaterialLedger.MAX_PARTS * MaterialLedger.MAX_STACK;
    static final StreamCodec<RegistryFriendlyByteBuf, MaterialPlan> CODEC =
            StreamCodec.ofMember(MaterialPlan::write, MaterialPlan::read);

    MaterialPlan {
        if (!RESULTS.contains(failure) || lines.size() > MAX_LINES) throw new IllegalArgumentException("Invalid plan");
        lines = List.copyOf(lines);
    }

    // Sum only *after* exact-component matching. A renamed stone may be returned while a plain
    // stone is needed. They must not cancel out, even though both display as the same item.
    record Line(Item item, long required, long debit, long missing, long refund, long overflow) {
        Line {
            if (item == null || item == Items.AIR || required < 0 || required > MAX_COUNT
                    || debit < 0 || debit > required || missing < 0 || missing > debit
                    || refund < 0 || refund > MAX_COUNT - (required - debit) || overflow < 0 || overflow > refund)
                throw new IllegalArgumentException("Invalid material counts");
        }

        long paid() { return required - debit + refund; }
        long delta() { return debit - refund; }
        private int priority() { return missing > 0 || overflow > 0 ? 0 : debit > 0 || refund > 0 ? 1 : 2; }
    }

    boolean ready() { return failure.isEmpty(); }

    static MaterialPlan error(String failure) {
        if (failure.isEmpty()) throw new IllegalArgumentException("Expected a material error");
        return new MaterialPlan(failure, false, List.of());
    }

    private static final class Counts {
        long required, debit, missing, refund, overflow;
    }

    static MaterialPlan inspect(FactoryWorld current, FactoryWorld staged, Collection<IItemHandler> nearby) {
        return inspect(current, staged, () -> nearby);
    }

    static MaterialPlan inspect(FactoryWorld current, FactoryWorld staged,
                                java.util.function.Supplier<Collection<IItemHandler>> nearby) {
        FactoryMaterials.Bill bill;
        try { bill = staged.price(null); }
        catch (RuntimeException unsupported) { return error("unsupported_material"); }
        return inspect(current, bill, nearby);
    }

    static MaterialPlan inspect(FactoryWorld current, FactoryMaterials.Bill bill,
                                java.util.function.Supplier<Collection<IItemHandler>> nearby) {
        var totals = new HashMap<Item, Counts>();
        Map<Key, Long> delta;
        try {
            for (var entry : bill.costs().totals().entrySet()) {
                var counts = totals.computeIfAbsent(entry.getKey(), ignored -> new Counts());
                counts.required = entry.getValue();
                if (totals.size() > MAX_LINES || counts.required > MAX_COUNT) return error("too_large");
            }
            // Same retained blocks, paid-only legacy semantics and exact keys as LayoutBook.install.
            delta = current.materials.difference(bill, null);
            for (var entry : delta.entrySet()) {
                var counts = totals.computeIfAbsent(entry.getKey().stack().getItem(), ignored -> new Counts());
                long n = entry.getValue();
                if (n > 0) counts.debit = Math.addExact(counts.debit, n);
                else counts.refund = Math.subtractExact(counts.refund, n);
                if (totals.size() > MAX_LINES || counts.refund > MAX_COUNT) return error("too_large");
            }
        } catch (RuntimeException unsupported) {
            return error("unsupported_material");
        }

        var assessment = MaterialExchange.inspect(delta, delta.isEmpty() ? List.of() : nearby.get());
        assessment.remaining().forEach((key, n) -> {
            var counts = totals.get(key.stack().getItem());
            if (n > 0) counts.missing = Math.addExact(counts.missing, n);
            else counts.overflow = Math.subtractExact(counts.overflow, n);
        });
        var lines = new ArrayList<Line>(totals.size());
        for (var entry : totals.entrySet()) {
            var c = entry.getValue();
            if (c.required - c.debit + c.refund > MAX_COUNT) return error("too_large");
            lines.add(new Line(entry.getKey(), c.required, c.debit, c.missing, c.refund, c.overflow));
        }
        lines.sort(Comparator.comparingInt(Line::priority).thenComparingInt(line -> Item.getId(line.item)));
        return new MaterialPlan(assessment.failure(), assessment.conditional(), lines);
    }

    // Five nonnegative counts below 2^35 and a registry ID: at most 30 bytes/row.
    private void write(RegistryFriendlyByteBuf buf) {
        buf.writeByte(RESULTS.indexOf(failure)).writeBoolean(conditional);
        buf.writeCollection(lines, (b, line) -> b.writeVarInt(Item.getId(line.item)).writeVarLong(line.required)
                .writeVarLong(line.debit).writeVarLong(line.missing).writeVarLong(line.refund).writeVarLong(line.overflow));
    }

    private static MaterialPlan read(RegistryFriendlyByteBuf buf) {
        int result = buf.readUnsignedByte();
        boolean conditional = buf.readBoolean();
        int count = buf.readVarInt();
        if (result >= RESULTS.size() || count < 0 || count > MAX_LINES) throw new IllegalArgumentException("Invalid plan header");
        var lines = new ArrayList<Line>(count);
        for (int i = 0; i < count; i++) {
            lines.add(new Line(Item.byId(buf.readVarInt()), buf.readVarLong(), buf.readVarLong(), buf.readVarLong(),
                    buf.readVarLong(), buf.readVarLong()));
        }
        return new MaterialPlan(RESULTS.get(result), conditional, lines);
    }
}
