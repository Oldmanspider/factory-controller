package dev.factorycontroller;

import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBehaviour;
import com.simibubi.create.foundation.blockEntity.behaviour.filtering.FilteringBehaviour;
import net.minecraft.core.HolderLookup;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.items.IItemHandler;

/** Single-use authorization for a synchronous edit, never transmitted, never stored in the layout. */
final class PanelCommit {
    private final PanelSession session;
    private final LayoutBook.Layout row;
    private final GaugeAction edit;
    private final FilteringBehaviour source;
    private boolean spent;

    private PanelCommit(PanelSession session, LayoutBook.Layout row, GaugeAction edit, FilteringBehaviour source) {
        this.session = session;
        this.row = row;
        this.edit = edit;
        this.source = source;
    }

    static PanelCommit bind(PanelSession session, LayoutBook.Layout row, GaugeAction edit) {
        if (!session.current(row, edit.menuId(), edit.viewId(), edit.revision())) return null;
        var world = session.world();
        switch (edit.kind()) {
            case CLEAR_PROMISES -> { return null; } // separate live-network authority
            case ADD_SLOT, MODE, CHANNEL -> { return new PanelCommit(session, row, edit, null); }
            default -> { }
        }
        var source = PanelSession.source(world, edit.target());
        if (source == null) return null;
        if (edit.kind() == GaugeAction.Kind.NATIVE && !PanelDevices.accepts(world, edit)) return null;
        if (edit.kind() != GaugeAction.Kind.NATIVE && edit.fromForm()
                && source instanceof FactoryPanelBehaviour panel && !PanelDevices.order(panel)) return null;
        return new PanelCommit(session, row, edit, source);
    }

    private boolean current(LayoutBook.Layout selected) {
        return selected == row && session.current(row, edit.menuId(), edit.viewId(), edit.revision())
                && (source == null || source == PanelSession.source(session.world(), edit.target()));
    }

    String submit(LayoutBook book, LayoutBook.Layout selected, ItemStack sample, IItemHandler inventory,
                  HolderLookup.Provider registries, ServerPlayer actor) {
        if (spent) return "changed";
        spent = true;
        if (!current(selected) || !book.available(selected)) return "changed";
        return book.editGauge(selected, edit, sample, inventory, registries, actor, this);
    }

    // Also used by internal edits. A staged slot must be a distinct reconstruction of the SAME device.
    boolean permits(LayoutBook.Layout selected, GaugeAction action, FactoryWorld staged, boolean before) {
        if (!spent || edit != action || !current(selected) || staged == session.world() || staged.isClosed()
                || staged.published() || staged.running() || !staged.frequency().equals(session.world().frequency())) return false;
        if (source == null || !before && (edit.kind() == GaugeAction.Kind.MOVE || edit.kind() == GaugeAction.Kind.REMOVE_SLOT))
            return true;
        var target = PanelSession.source(staged, edit.target());
        if (target == null || target == source || target.blockEntity == source.blockEntity
                || target.getWorld() == source.getWorld() || target.getClass() != source.getClass()
                || target.blockEntity.getBlockState().getBlock() != source.blockEntity.getBlockState().getBlock()) return false;
        if (source instanceof FactoryPanelBehaviour live && target instanceof FactoryPanelBehaviour copy) {
            if (FluidGauges.fluid(live) != FluidGauges.fluid(copy)) return false;
            if (PanelDevices.custom(live) && NativeSlots.type(live) != NativeSlots.type(copy)) return false;
        }
        return true;
    }
}
