package dev.factorycontroller;

import java.lang.reflect.Method;
import java.util.Optional;

import com.mojang.blaze3d.vertex.PoseStack;
import com.simibubi.create.foundation.blockEntity.behaviour.filtering.FilteringBehaviour;
import com.simibubi.create.foundation.blockEntity.behaviour.ValueBoxRenderer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.block.model.ItemOverrides;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.resources.model.BuiltInModel;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.client.extensions.common.IClientItemExtensions;

/** Loaded only when displaying a typed resource slot. Reuse the user's fluid-vs-item rendering preference. */
final class FluidDisplay {
    private static final String CLIENT = "com.yision.fluidlogistics.content.logistics.factoryGauge.client.";
    private static final String API = "com.yision.fluidlogistics.api.packager.";
    private static final String PROXY_RENDERER = "com.yision.fluidlogistics.content.logistics.fluidPackage.client.FluidProxyItemRenderer";
    private static final boolean REVIEWED_PROXY = net.neoforged.fml.ModList.get() != null
            && net.neoforged.fml.ModList.get().getModContainerById("fluidlogistics")
                    .map(mod -> mod.getModInfo().getVersion().toString().equals("1.3.3")).orElse(false);
    private static final Method WORLD = find(CLIENT + "FactoryGaugeWorldFluidRenderer", "tryRender", FilteringBehaviour.class,
            ItemStack.class, PoseStack.class, MultiBufferSource.class, int.class);
    private static final Method ICON = find(CLIENT + "FactoryPanelFluidPreviewRenderer", "render", GuiGraphics.class,
            ItemStack.class, int.class, int.class);
    private static final Object COMPACT = compact();
    private static final Method FORMAT = COMPACT == null ? null : find(API + "PackageResources", "formatAmount",
            ItemStack.class, int.class, COMPACT.getClass());
    private static Object compact() {
        try { return Class.forName(API + "PackageResourceDisplay$Format").getField("COMPACT").get(null); }
        catch (ReflectiveOperationException | LinkageError unavailable) { return null; }
    }
    private static Method find(String name, String method, Class<?>... args) {
        try { return Class.forName(name, false, FluidDisplay.class.getClassLoader()).getMethod(method, args); }
        catch (ReflectiveOperationException | LinkageError unavailable) { return null; }
    }
    static boolean renderFilter(FilteringBehaviour panel, PoseStack pose, MultiBufferSource out, int light) {
        if (WORLD == null || panel == null || !FluidGauges.proxy(panel.getFilter())) return false;
        var local = new PoseStack();
        local.mulPose(pose.last().pose());
        try {
            // The caller has already applied the behaviour's complete ValueBoxTransform.
            var stack = panel.getFilter();
            if ((boolean) WORLD.invoke(null, panel, stack, local, out, light)) return true;
            // In item mode the add-on falls through to Create. Only its reviewed 1.3.3 renderer
            // draws a Catnip fluid box here; never dispatch arbitrary custom model callbacks.
            if (!REVIEWED_PROXY) return false;
            var model = Minecraft.getInstance().getItemRenderer().getItemModelShaper().getItemModel(stack);
            if (model == null || model.getClass() != BuiltInModel.class || model.getOverrides() != ItemOverrides.EMPTY
                    || stack.hasFoil() || !PROXY_RENDERER.equals(IClientItemExtensions.of(stack).getCustomRenderer().getClass().getName()))
                return false;
            ValueBoxRenderer.renderItemIntoValueBox(stack, local, out, light, OverlayTexture.NO_OVERLAY);
            return true;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) { return false; }
    }
    static boolean icon(GuiGraphics g, ItemStack stack, int x, int y) {
        if (ICON == null || !FluidGauges.proxy(stack)) return false;
        g.pose().pushPose();
        try {
            ICON.invoke(null, g, stack, x, y);
            return true;
        } catch (ReflectiveOperationException | LinkageError unavailable) { return false; }
        finally { g.pose().popPose(); }
    }
    static String format(ItemStack stack, int amount) {
        if (FORMAT != null && !stack.isEmpty()) try {
            var result = (Optional<?>) FORMAT.invoke(null, stack, amount, COMPACT);
            if (result.isPresent()) return result.get().toString();
        } catch (ReflectiveOperationException | LinkageError unavailable) { /* raw native fluid unit */ }
        return amount + " mB";
    }
}
