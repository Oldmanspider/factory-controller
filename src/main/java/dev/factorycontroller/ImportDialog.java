package dev.factorycontroller;

import java.util.function.Consumer;

import dev.factorycontroller.LayoutAction.Kind;
import net.minecraft.Util;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.chat.Component;

/** Modal confirmation footer. Only a deliberate click on a rendered, current quote can spend items. */
final class ImportDialog {
    private final LayoutAction.Plan plan;
    private final MaterialPlanView table;
    private final long activeAt;

    ImportDialog(LayoutAction.Plan plan) {
        this.plan = plan;
        table = new MaterialPlanView(plan.data());
        activeAt = Util.getMillis() + 350;
    }

    boolean showing(LayoutAction.Plan current) { return plan == current; }

    void scroll(double delta) { table.scroll(delta); }

    private static int buttonWidth(int width) { return Math.max(1, Math.min(112, (width - 20) / 3)); }

    static Kind hit(int width, int height, int x, int y) {
        if (y < height - 22 || y >= height - 3) return null;
        int w = buttonWidth(width);
        int column = x - (width - 3 * w - 8) / 2;
        if (column < 0 || column >= 3 * w + 8 || column % (w + 4) >= w) return null;
        return switch (column / (w + 4)) {
            case 0 -> Kind.CANCEL;
            case 1 -> Kind.IMPORT;
            default -> Kind.CONFIRM;
        };
    }

    void render(GuiGraphics g, Font font, int width, int height, int x, int y, boolean replacing) {
        g.fill(0, 0, width, height, 0xff24232f);
        table.render(g, width, height, x, y);
        Kind over = hit(width, height, x, y);
        int w = buttonWidth(width), left = (width - 3 * w - 8) / 2;
        button(g, font, left, height - 22, w, "plan_cancel", true, over == Kind.CANCEL, 0xff484954);
        button(g, font, left + w + 4, height - 22, w, "plan_retry", true, over == Kind.IMPORT, 0xff465a72);
        button(g, font, left + (w + 4) * 2, height - 22, w, replacing ? "plan_replace" : "plan_accept",
                plan.data().ready() && Util.getMillis() >= activeAt, over == Kind.CONFIRM, 0xff386552);
    }

    private static void button(GuiGraphics g, Font font, int x, int y, int w, String key, boolean enabled, boolean hot, int color) {
        g.fill(x, y, x + w, y + 19, enabled ? color : 0xff32323c);
        g.renderOutline(x, y, w, 19, enabled && hot ? 0xffffcb74 : 0xff787484);
        String label = Component.translatable("gui.factory_controller." + key).getString();
        g.drawCenteredString(font, font.plainSubstrByWidth(label, Math.max(0, w - 6)), x + w / 2, y + 6,
                enabled ? 0xfff6ecda : 0xff898794);
    }

    void act(Kind kind, FactoryControllerMenu menu, Consumer<LayoutAction> send) {
        if (kind == null || !showing(menu.plan) || menu.revision != plan.revision()) return;
        if (kind == Kind.CONFIRM && (!plan.data().ready() || Util.getMillis() < activeAt)) return;
        if (kind != Kind.CANCEL && kind != Kind.IMPORT && kind != Kind.CONFIRM) return;
        menu.plan = null;
        send.accept(new LayoutAction(menu.containerId, plan.revision(), kind, plan.ticket(), menu.scroll, ""));
    }
}
