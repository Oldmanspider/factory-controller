package dev.factorycontroller;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;

/** Client-only, read-only bill. Confirmation, refresh and dismissal belong to the screen. */
final class MaterialPlanView {
    private static final int GOLD = 0xffffcc70, TEXT = 0xfff6ecda, DIM = 0xffbdbbca;
    private static final int GREEN = 0xff8ce299, RED = 0xffff867b, BLUE = 0xff84d9ff;
    private static final String[] HEADERS = {"required", "paid", "debit", "missing", "refund", "overflow"};
    private static final int TOP = 66, FOOT = 24 + 18;
    private final MaterialPlan plan;
    private final boolean unknown;
    private long missing, overflow, refund;
    private int first, visible = 1;

    MaterialPlanView(MaterialPlan plan) {
        this.plan = plan;
        unknown = plan.failure().equals("storage_error");
        for (var line : plan.lines()) {
            missing += line.missing();
            overflow += line.overflow();
            refund += line.refund();
        }
    }

    void scroll(double delta) {
        int step = Math.min(3, visible);
        first = Mth.clamp(first - (int) Math.signum(delta) * step, 0, Math.max(0, plan.lines().size() - visible));
    }

    private static String text(String key, Object... args) {
        return Component.translatable("gui.factory_controller.plan." + key, args).getString();
    }

    private String status() {
        if (!plan.ready() && missing == 0 && overflow == 0) {
            if (plan.failure().equals("missing_materials") || plan.failure().equals("no_space"))
                return Component.translatable("gui.factory_controller." + plan.failure()).getString();
            return text(plan.failure());
        }
        if (missing != 0 && overflow != 0) return text("both", missing, overflow);
        if (overflow != 0) return text("full", overflow);
        if (missing != 0) return text(refund > 0 ? "short_fits" : "short", missing);
        return text(refund > 0 ? "fits" : "ready");
    }

    void render(GuiGraphics g, int width, int height, int mx, int my) {
        var font = Minecraft.getInstance().font;
        int left = Math.max(6, (width - 630) / 2), right = width - left, span = right - left;
        boolean compact = span < 440;
        int row = compact ? 31 : 20;
        int col = Math.min(65, (span - (compact ? 0 : 122)) / HEADERS.length);
        int columns = right - col * HEADERS.length;
        int size = plan.lines().size();
        visible = Math.max(1, (height - FOOT - TOP) / row);
        first = Math.min(first, Math.max(0, size - visible));
        int end = Math.min(size, first + visible);

        g.fill(0, 0, width, height, 0xff17171f);
        g.fill(left - 2, 4, right + 2, 21, 0xff393441);
        String range = size > visible ? text("range", first + 1, end, size) : "";
        label(g, font, text("title"), left + 4, 9, span - font.width(range) - 10, GOLD);
        g.drawString(font, range, right - font.width(range) - 3, 9, DIM, false);
        label(g, font, status(), left + 3, 26, span - 6, plan.ready() ? GREEN : RED);
        label(g, font, text(plan.conditional() ? "conditional" : "estimate"), left + 3, 38, span - 6,
                plan.conditional() ? GOLD : DIM);
        g.fill(left - 2, 51, right + 2, TOP - 1, 0xff312f3c);
        if (!compact) label(g, font, text("item"), left + 4, 54, columns - left - 5, DIM);
        for (int i = 0; i < HEADERS.length; i++)
            cell(g, font, text(HEADERS[i]), columns + col * i, 54, col, DIM);
        if (size == 0 && plan.ready()) label(g, font, text("empty"), left + 4, TOP + 8, span - 8, DIM);

        String detail = text("components");
        for (int i = first; i < end; i++) {
            var line = plan.lines().get(i);
            int y = TOP + (i - first) * row;
            boolean hover = mx >= left && mx < right && my >= y && my < y + row;
            g.fill(left - 2, y, right + 2, y + row - 1, hover ? 0xff45404c : (i & 1) == 0 ? 0xff262532 : 0xff201f2a);
            var name = PreviewMesh.itemName(line.item()).getString();
            if (hover) detail = text("delta", line.delta() > 0 ? "+" + line.delta() : line.delta(), name);
            PreviewMesh.icon(g, line.item(), left + 10, y + 9);
            label(g, font, name, left + 23, y + 5, (compact ? right : columns) - left - 26, TEXT);
            int baseline = y + (compact ? 19 : 5);
            cell(g, font, line.required(), columns, baseline, col, TEXT);
            cell(g, font, line.paid(), columns + col, baseline, col, TEXT);
            cell(g, font, line.debit(), columns + 2 * col, baseline, col, GOLD);
            cell(g, font, unknown ? "?" : line.missing(), columns + 3 * col, baseline, col, RED);
            cell(g, font, line.refund(), columns + 4 * col, baseline, col, BLUE);
            cell(g, font, unknown ? "?" : line.overflow(), columns + 5 * col, baseline, col, RED);
        }
        label(g, font, detail, left + 3, height - FOOT + 4, span - 6, DIM);
    }

    private static void cell(GuiGraphics g, Font font, Object value, int x, int y, int width, int color) {
        String s = value.toString();
        int pixels = Math.max(1, font.width(s));
        float scale = Math.min(1f, (width - 2f) / pixels);
        g.pose().pushPose();
        try {
            g.pose().translate(x + (width - pixels * scale) / 2, y + (1 - scale) * 4, 0);
            g.pose().scale(scale, scale, 1);
            g.drawString(font, s, 0, 0, s.equals("0") ? 0xff918e9c : color, false);
        } finally { g.pose().popPose(); }
    }

    private static void label(GuiGraphics g, Font font, String s, int x, int y, int width, int color) {
        if (width <= 6) return;
        if (font.width(s) > width) s = font.plainSubstrByWidth(s, width - font.width("…")) + "…";
        g.drawString(font, s, x, y, color, false);
    }
}
