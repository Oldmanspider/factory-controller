package dev.factorycontroller;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBehaviour;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;

/** Create: Improve 1.4.5 (FuuyiFIm). Do not load optional classes on the ordinary gauge path. */
final class ImproveDemand {
    private ImproveDemand() {}
    static void verify() throws ReflectiveOperationException {
        var api = Access.INSTANCE;
        if (api == null) throw new IllegalStateException("Missing Create: Improve demand mode bindings");
        if (api.demand.getReturnType() != boolean.class) throw new NoSuchMethodException("createimp$isDemandMode():boolean");
        if (api.enabled.getType() != boolean.class) throw new NoSuchFieldException("factoryDemandModeEnabled:boolean");
        if (api.toggles.getType().getField("templateDemandModeEnabled").getType() != boolean.class)
            throw new NoSuchFieldException("templateDemandModeEnabled:boolean");
    }

    // MixinFactoryPanelBehaviour injects HEAD/cancellable at Create's tickRequests. With the feature
    // disabled or no inputs it clears the flag and RETURNS WITHOUT CANCELLING (ordinary ordering!).
    // Read the live config on each preflight. The native ticker alone owns batching and promises.
    static boolean ready(FactoryPanelBehaviour panel) {
        Access api = Access.INSTANCE;
        if (api == null) return false;
        try {
            return Boolean.TRUE.equals(api.demand.invoke(panel))
                    && api.enabled.getBoolean(api.toggles.get(api.functions.get(api.config.invoke(null))));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) { return false; }
    }

    // Save the live pre-write bit, not the desired disk value. A disabled config can make the two
    // differ. Restoring it does not bypass ready(): publishing and ticking still check live config.
    static void write(FactoryPanelBehaviour panel, CompoundTag data, HolderLookup.Provider registries) {
        Access api = Access.INSTANCE;
        boolean restore = false;
        if (api != null) {
            try {
                restore = Boolean.TRUE.equals(api.demand.invoke(panel));
            } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) { /* disk guard below */ }
        }
        try {
            panel.write(data, registries, false);
        } finally {
            if (restore) {
                try {
                    api.setDemand.invoke(panel, true);
                } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
                    // AddonPanels.written preserves the disk flag; ready() blocks any fallback execution.
                }
            }
        }
    }

    static void clear(FactoryPanelBehaviour panel) {
        set(panel, false);
    }

    static boolean set(FactoryPanelBehaviour panel, boolean value) {
        Access api = Access.INSTANCE;
        if (api == null) return !value;
        try {
            api.setDemand.invoke(panel, value);
            return Boolean.valueOf(value).equals(api.demand.invoke(panel));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            throw new AddonPanels.Unsupported("addon_improve");
        }
    }

    private record Access(Method demand, Method setDemand, Method config, Field functions, Field toggles, Field enabled) {
        private static final Access INSTANCE = resolve();

        private static Access resolve() {
            try {
                if (!AddonCompatibility.IMPROVE.installed()) return null;
                var loader = FactoryPanelBehaviour.class.getClassLoader();
                var mixin = Class.forName("com.molox.createimp.util.IFactoryPanelBehaviourDemandMode", false, loader);
                if (!mixin.isAssignableFrom(FactoryPanelBehaviour.class))
                    throw new IllegalStateException("FactoryPanelBehaviour missing " + mixin.getName());
                Method config = Class.forName("com.molox.createimp.CreateImp", false, loader).getMethod("getConfig");
                Field functions = config.getReturnType().getField("functionConfig");
                Field toggles = functions.getType().getField("featureToggles");
                return new Access(mixin.getMethod("createimp$isDemandMode"), mixin.getMethod("createimp$setDemandMode", boolean.class),
                        config, functions, toggles, toggles.getType().getField("factoryDemandModeEnabled"));
            } catch (ReflectiveOperationException error) { throw new IllegalStateException("Create: Improve demand mode API", error); }
        }
    }
}
