package dev.factorycontroller;

import com.mojang.blaze3d.vertex.PoseStack;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelRenderer;
import net.liukrast.deployer.lib.logistics.board.AbstractPanelBehaviour;
import net.liukrast.eg.content.logistics.board.DisplayGaugeRenderer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.core.BlockPos;
import org.joml.Matrix4f;

/** Render only the reviewed callbacks. Both upstream renderers expect board, not slot, space. */
final class NativePanelRender {
    record Readout(net.minecraft.world.item.Item icon, net.minecraft.network.chat.Component value) {}

    private static AbstractPanelBehaviour current(ClientFactoryLevel level, FactorySnapshot.Gauge gauge) {
        if (level.behaviour(gauge.key()) instanceof AbstractPanelBehaviour panel && panel.getWorld() == level
                && panel.isActive() && gauge.key().equals(panel.getPanelPosition()) && NativeSlots.type(panel) == gauge.device().type())
            return panel;
        return null; // An incompatible display tag can retire one mirror without closing the canvas.
    }

    static net.minecraft.world.item.Item icon(ClientFactoryLevel level, FactorySnapshot.Gauge gauge) {
        var panel = current(level, gauge);
        return panel == null ? net.minecraft.world.item.Items.AIR : panel.getItem();
    }

    static Readout readout(ClientFactoryLevel level, FactorySnapshot.Gauge gauge) {
        var panel = current(level, gauge);
        if (panel == null) return null;
        return new Readout(panel.getItem(), panel.getDisplayLinkComponent(false));
    }

    static void draw(ClientFactoryLevel level, FactoryPanelPosition key, NativeFrame frame, BlockPos origin,
                     Matrix4f view, MultiBufferSource buffers, int light, int overlay) {
        if (!(level.behaviour(key) instanceof AbstractPanelBehaviour panel) || panel.getWorld() != level
                || !panel.isActive() || !key.equals(panel.getPanelPosition()) || NativeSlots.type(panel) != frame.type()) return;
        var pose = new PoseStack();
        pose.mulPose(view);
        var p = key.pos();
        pose.translate(p.getX() - origin.getX(), p.getY() - origin.getY(), p.getZ() - origin.getZ());
        // Mirror has a single sampled value, no running player or ticker. Do not iterate the global
        // renderer registry: that also runs unrelated callbacks installed by other mods.
        if (frame.type() == NativeFrame.Type.LED || frame.type().path.equals("dial")
                || frame.type().path.equals("corner") || frame.type().path.equals("nixie"))
            DisplayGaugeRenderer.render(panel, 1, pose, buffers, light, overlay);
        else if (panel.getBulbState() != AbstractPanelBehaviour.BulbState.DISABLED)
            FactoryPanelRenderer.renderBulb(panel, 1, pose, buffers, light, overlay);
    }
}
