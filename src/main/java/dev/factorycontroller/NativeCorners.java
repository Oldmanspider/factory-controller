package dev.factorycontroller;

import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBehaviour;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition;
import net.liukrast.eg.content.logistics.board.corner.CornerPanelBehaviour;

/** EG normally creates the twin in tick(), after the purchase. Our geometry is immutable by then. */
final class NativeCorners {
    private static final java.lang.reflect.Method CREATE = creation();
    private static java.lang.reflect.Method creation() {
        try {
            var m = CornerPanelBehaviour.class.getDeclaredMethod("createPair");
            if (m.getReturnType() != boolean.class || !m.trySetAccessible()) throw new IllegalStateException("Corner placement");
            return m;
        } catch (ReflectiveOperationException failure) { throw new IllegalStateException(failure); }
    }
    static boolean place(FactoryWorld world, FactoryPanelBehaviour panel) {
        if (!(panel instanceof CornerPanelBehaviour owner)) return true;
        var level = (FactoryLevel) owner.getWorld();
        if (world.published() || world.running() || level.pairing || owner.getPair() != null) return false;
        level.pairing = true;
        try {
            if (!(boolean) CREATE.invoke(owner) || owner.getPair() == null
                    || !(world.panelAt(owner.getPair()) instanceof CornerPanelBehaviour twin)
                    || twin.drawsCable() || !owner.drawsCable() || twin.getWorld() != level) return false;
            // AbstractPanelBehaviour.setNetwork does not stamp a signal device's owner.
            twin.network = world.frequency();
            return valid(world, owner) && valid(world, twin) && world.positionsView().size() <= FactoryLimits.blocks()
                    && world.activePanels() <= FactoryLimits.panels() && world.boards().size() <= FactoryImporter.MAX_PANELS;
        } catch (ReflectiveOperationException failure) { throw new IllegalStateException("Corner placement", failure); }
        finally { level.pairing = false; }
    }
    static boolean valid(FactoryWorld world, FactoryPanelBehaviour panel) {
        if (!(panel instanceof CornerPanelBehaviour corner)) return true;
        var key = corner.getPair();
        if (key == null || key.pos().equals(corner.getPos()) || key.pos().distManhattan(corner.getPos()) > 2
                || !(PanelSession.local(world, key) instanceof CornerPanelBehaviour other)
                || !corner.getPanelPosition().equals(other.getPair()) || other.drawsCable() == corner.drawsCable()) return false;
        return corner.targetedBy.size() + other.targetedBy.size() <= 1
                && (corner.targetedBy.isEmpty() || corner.targeting.isEmpty());
    }
    static FactoryPanelPosition pair(FactoryPanelBehaviour panel) {
        return panel instanceof CornerPanelBehaviour corner ? corner.getPair() : null;
    }
    static boolean twin(FactoryPanelBehaviour panel) {
        return panel instanceof CornerPanelBehaviour corner && !corner.drawsCable();
    }
}
