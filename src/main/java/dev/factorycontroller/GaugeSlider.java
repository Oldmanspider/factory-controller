package dev.factorycontroller;

import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBehaviour;
import com.simibubi.create.foundation.blockEntity.behaviour.ValueSettingsBehaviour.ValueSettings;
import com.simibubi.create.foundation.blockEntity.behaviour.ValueSettingsBoard;
import com.simibubi.create.foundation.blockEntity.behaviour.ValueSettingsScreen;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.core.BlockPos;

/** Embedded only: never install a second screen or dispatch a world-coordinate settings packet. */
final class GaugeSlider extends ValueSettingsScreen {
    private final ValueSettings initial;
    private boolean interactive;

    static GaugeSlider open(FactoryPanelBehaviour panel, int width, int height) {
        if (panel == null || !(panel.getWorld() instanceof ClientFactoryLevel level)
                || level.behaviour(panel.getPanelPosition()) != panel) return null;
        var spec = PanelGesture.board(panel);
        if (spec == null) return null;
        var slider = new GaugeSlider(spec.nativeBoard(), spec.initial());
        slider.init(Minecraft.getInstance(), width, height);
        return slider;
    }

    private GaugeSlider(ValueSettingsBoard board, ValueSettings initial) {
        super(BlockPos.ZERO, board, initial, ignored -> {}, -1);
        this.initial = initial;
    }

    @Override public void tick() {
        super.tick();
        interactive = true; // Create warps to the initial value on init; never sample the pre-warp click.
    }

    void draw(GuiGraphics g, int x, int y, float partial) {
        g.pose().pushPose();
        try {
            g.pose().translate(0, 0, 175);
            renderBackground(g, x, y, partial);
            renderWindow(g, x, y, partial);
        } finally { g.pose().popPose(); }
    }

    ValueSettings changed(double x, double y) {
        if (!interactive || x < 0 || y < 0 || x >= width || y >= height) return null;
        var selected = getClosestCoordinate((int) x, (int) y);
        return selected.equals(initial) ? null : selected;
    }

    @Override protected void saveAndClose(double x, double y) {} // GaugeDialog owns the release.
    @Override public void onClose() {} // Never close the player's controller menu.
}
