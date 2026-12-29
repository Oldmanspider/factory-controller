package dev.factorycontroller;

import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBehaviour;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition;
import com.simibubi.create.foundation.blockEntity.behaviour.filtering.FilteringBehaviour;
import dev.factorycontroller.LayoutBook.Layout;

/** Identity of a server-approved preview, not merely a location. Pickers outlive the parent stream. */
record PanelSession(int menu, int view, long revision, FactoryWorld world, long geometry) {
    boolean current(Layout row, int menuId, int viewId, long version) {
        return menu == menuId && view == viewId && revision == version && revision >= 0 && row != null
                && row.contentVersion() == version && world != null && world == row.world() && !world.isClosed()
                && world.published() && !world.running() && geometry == world.geometryVersion();
    }

    /** Always resolve by position in the owning layout. Never accept a cached or client-supplied BE. */
    static FactoryPanelBehaviour local(FactoryWorld world, FactoryPanelPosition key) {
        if (world == null || world.isClosed()) return null;
        var board = world.boardAt(key.pos());
        if (!world.owns(key.pos(), board)) return null;
        var panel = board.panels.get(key.slot());
        return panel != null && panel.blockEntity == board && panel.isActive() && panel.getPanelPosition().equals(key)
                && board.getBehaviour(FactoryPanelBehaviour.getTypeForSlot(key.slot())) == panel
                && world.frequency().equals(panel.network) ? panel : null;
    }

    static FilteringBehaviour source(FactoryWorld world, FactoryPanelPosition key) {
        if (world == null || world.isClosed()) return null;
        var template = world.templateAt(key.pos());
        if (template == null) return local(world, key);
        var panel = template.slots.get(key.slot());
        if (panel == null || !panel.isActive() || panel.blockEntity != template.entity
                || !world.owns(key.pos(), template.entity)) return null;
        try { return world.frequency().equals(TemplateEdit.Fields.NETWORK.get(panel)) ? panel : null; }
        catch (ReflectiveOperationException failure) { throw new AddonPanels.Unsupported("addon_improve"); }
    }
}
