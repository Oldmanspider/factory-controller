package dev.factorycontroller;

import java.util.List;
import java.util.Set;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.fml.loading.FMLLoader;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

/** Runs before ModList, registries and client classes exist. Never resolve an optional target here. */
public final class NativeMixinGate implements IMixinConfigPlugin {
    static boolean reviewed(String deployer, String extra) {
        return "1.4.0".equals(deployer) && "2.5.0".equals(extra);
    }

    @Override public boolean shouldApplyMixin(String target, String mixin) {
        var list = FMLLoader.getLoadingModList();
        // PanelMove also targets Create directly; gate its optional target, not the entire mixin.
        if (target.startsWith("com.molox.createimp.")) return list != null && list.getModFileById("createimp") != null;
        if (target.startsWith("com.yision.fluidlogistics.")) return list != null && list.getModFileById("fluidlogistics") != null;
        if (!mixin.endsWith(".NativePanelHostMixin") && !mixin.endsWith(".NativePanelSubmitMixin") && !mixin.endsWith(".NativeExpressionMixin")) return true;
        if (FMLLoader.getDist() != Dist.CLIENT || list == null) return false;
        String deployer = null, extra = null;
        for (var info : list.getMods()) {
            if (info.getModId().equals("deployer")) deployer = info.getVersion().toString();
            if (info.getModId().equals("extra_gauges")) extra = info.getVersion().toString();
        }
        return reviewed(deployer, extra);
    }

    @Override public void onLoad(String pkg) {}
    @Override public String getRefMapperConfig() { return null; }
    @Override public void acceptTargets(Set<String> own, Set<String> others) {}
    @Override public List<String> getMixins() { return null; }
    @Override public void preApply(String name, ClassNode node, String mixin, IMixinInfo info) {}
    @Override public void postApply(String name, ClassNode node, String mixin, IMixinInfo info) {}
}
