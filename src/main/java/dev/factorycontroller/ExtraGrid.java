package dev.factorycontroller;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBehaviour;

/** Extra Gauges 2.5.0: a row stride on an ordinary panel, not another kind of order. */
final class ExtraGrid {
    private ExtraGrid() {}
    private record Access(MethodHandle read, MethodHandle write) {}
    private static final Access API = bind();

    private static Access bind() {
        try {
            var type = Class.forName("net.liukrast.eg.mixinExtension.WidthModifier", false, ExtraGrid.class.getClassLoader());
            if (!type.isAssignableFrom(FactoryPanelBehaviour.class)) return null;
            var lookup = MethodHandles.publicLookup();
            return new Access(lookup.findVirtual(type, "extra_gauges$getWidth", MethodType.methodType(int.class)),
                    lookup.findVirtual(type, "extra_gauges$setWidth", MethodType.methodType(void.class, int.class)));
        } catch (ReflectiveOperationException | LinkageError unavailable) { return null; }
    }

    // Zero means no extension: keep the 0.9.0 square rules, including Improve's 5x5 etc.
    static boolean valid(int cells, int width) {
        return width == 0 ? PanelForm.validSize(cells) : width >= 4 && width <= 9 && cells % width == 0
                && cells / width >= 3 && cells / width <= 9;
    }

    static boolean available() { return API != null; }

    static boolean matches(FactoryPanelBehaviour panel, int width) {
        if (!available()) return false;
        try { return (int) API.read.invoke(panel) == width; }
        catch (Throwable failure) { throw incompatible(failure); }
    }

    // Never send FactoryPanelChangeSizePacket: that packet resolves a physical player's world.
    static void set(FactoryPanelBehaviour panel, int width) {
        if (!available() || width < 3 || width > 9) throw new AddonPanels.Unsupported("addon_extra");
        try { API.write.invoke(panel, width); }
        catch (Throwable failure) { throw incompatible(failure); }
        if (!matches(panel, width)) throw new AddonPanels.Unsupported("addon_extra");
    }

    private static RuntimeException incompatible(Throwable failure) {
        if (failure instanceof Error fatal && !(fatal instanceof LinkageError)) throw fatal;
        var error = new AddonPanels.Unsupported("addon_extra");
        error.initCause(failure);
        return error;
    }
}
