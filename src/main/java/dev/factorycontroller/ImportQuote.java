package dev.factorycontroller;

import java.util.Collection;
import java.util.function.Supplier;

import dev.factorycontroller.LayoutBook.Layout;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.items.IItemHandler;

/** One menu owns at most one parsed, unpublished schematic for up to a minute. Never commit a
 * different upload merely because the new file has the same name. Inventory is NOT reserved. */
final class ImportQuote implements AutoCloseable {
    private static final int LIFETIME = 20 * 60;
    private final Layout row;
    private final FactoryWorld original;
    private final long version;
    private final ItemStack paper;
    private final int ticket;
    private final int issuedAt;
    private final FactoryMaterials.Scan pricing;
    private FactoryWorld staged;

    ImportQuote(Layout row, FactoryWorld staged, int ticket, int now) {
        this(row, staged, ticket, now, null);
    }

    ImportQuote(Layout row, FactoryWorld staged, int ticket, int now, FactoryMaterials.Scan pricing) {
        if (staged.published() || staged.running() || staged.isClosed() || !staged.materials.empty())
            throw new IllegalArgumentException("A quote requires an unpublished import");
        if (pricing != null) pricing.bill(staged);
        this.pricing = pricing;
        this.row = row;
        original = row.world();
        version = row.contentVersion();
        paper = row.getStackInSlot(0).copy();
        this.staged = staged;
        this.ticket = ticket;
        issuedAt = now;
    }

    boolean matches(int id) { return ticket == id; }

    boolean valid(int now) {
        int age = now - issuedAt; // tick counter can wrap while a menu is open
        return staged != null && (pricing == null || pricing.current(staged))
                && age >= 0 && age < LIFETIME && row.contentVersion() == version
                && original != null && original == row.world() && !original.isClosed() && !original.running()
                && !paper.isEmpty() && ItemStack.matches(paper, row.getStackInSlot(0));
    }

    String confirm(LayoutBook book, int id, long revision, int now, Supplier<Collection<IItemHandler>> source) {
        if (!matches(id) || version != revision || !valid(now)) return "changed";
        var next = staged;
        staged = null; // transfer ownership exactly once, even if a handler re-enters
        return book.install(row, next, source, pricing);
    }

    @Override public void close() {
        if (staged != null) staged.release();
        staged = null;
    }
}
