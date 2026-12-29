package dev.factorycontroller;

import java.util.List;

import com.simibubi.create.AllBlocks;
import com.simibubi.create.AllDataComponents;
import com.simibubi.create.AllItems;
import com.simibubi.create.content.equipment.clipboard.ClipboardContent;
import com.simibubi.create.content.equipment.clipboard.ClipboardOverrides.ClipboardType;
import com.simibubi.create.foundation.gui.AllGuiTextures;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

/** View-local controls. The picker never calls a container click or owns a second inventory. */
final class PreviewTools {
    private final ItemStack clipboard = AllBlocks.CLIPBOARD.asStack();
    private final ItemStack quill = AllItems.SCHEMATIC_AND_QUILL.asStack();
    private final ItemStack chest = new ItemStack(Items.CHEST);
    private ItemStack sample = ItemStack.EMPTY;
    private int inventoryVersion, menuVersion;
    boolean editing, picking;
    BuildSelection choice = BuildSelection.EMPTY;

    PreviewTools() {
        clipboard.set(AllDataComponents.CLIPBOARD_CONTENT, ClipboardContent.EMPTY.setType(ClipboardType.WRITTEN));
    }

    private static Component text(String key, Object... args) {
        return Component.translatable("gui.factory_controller.preview." + key, args);
    }

    void refresh(Inventory inventory, int stateId) {
        if (menuVersion == stateId && inventoryVersion == inventory.getTimesChanged()) return;
        menuVersion = stateId;
        inventoryVersion = inventory.getTimesChanged();
        if (!choice.empty()) choice = choice.refresh(inventory);
    }

    enum Button { MATERIALS, EDIT, PICK }

    record Stroke(double x, double y, int button, long revision, PreviewMesh.Hit hit) {
        boolean moved(double mx, double my) { return Math.hypot(mx - x, my - y) > 3; }
    }

    static Button button(int w, int h, double x, double y, boolean materials) {
        if (x >= w - 48 && x < w - 30 && y >= 6 && y < 24) return Button.MATERIALS;
        if (!materials && y >= h - 23 && y < h - 5) {
            if (x >= w - 48 && x < w - 30) return Button.EDIT;
            if (x >= w - 26 && x < w - 8) return Button.PICK;
        }
        return null;
    }

    void render(GuiGraphics g, Font font, int w, int h, int mx, int my, boolean materials, boolean paused) {
        Button hot = button(w, h, mx, my, materials);
        icon(g, w - 48, 6, clipboard, materials, hot == Button.MATERIALS, false, false);
        if (!materials) {
            icon(g, w - 48, h - 23, quill, editing, hot == Button.EDIT, !editing, !paused);
            if (sample.getItem() != choice.item()) sample = choice.empty() ? ItemStack.EMPTY : new ItemStack(choice.item());
            icon(g, w - 26, h - 23, choice.empty() ? chest : sample, picking, hot == Button.PICK, choice.empty(), !paused);
            if (!choice.empty()) {
                String count = Integer.toString(choice.count());
                float scale = Math.min(1f, 17f / font.width(count));
                g.pose().pushPose();
                try {
                    g.pose().translate(w - 8, h - 5, 0);
                    g.pose().scale(scale, scale, 1);
                    g.renderItemDecorations(font, sample, -17, -17, count);
                } finally { g.pose().popPose(); }
            }
        }
        if (hot == null || picking) return;
        Component hint = switch (hot) {
            case MATERIALS -> text(materials ? "close_materials" : "materials");
            case EDIT -> text(!paused ? "pause_first" : editing ? "edit_off" : "edit_on");
            case PICK -> !paused ? text("pause_first") : choice.empty() ? text("pick")
                    : text("picked", PreviewMesh.itemName(choice.item()), choice.count());
        };
        g.renderTooltip(font, hint, mx, my);
    }

    private static void icon(GuiGraphics g, int x, int y, ItemStack stack, boolean down, boolean hot,
                             boolean muted, boolean disabled) {
        var bg = disabled ? AllGuiTextures.BUTTON_DISABLED : down ? AllGuiTextures.BUTTON_DOWN
                : hot ? AllGuiTextures.BUTTON_HOVER : AllGuiTextures.BUTTON;
        bg.render(g, x, y);
        g.renderItem(stack, x + 1, y + 1);
        if (muted) g.fill(x + 1, y + 1, x + 17, y + 17, 215, hot && !disabled ? 0x76858585 : 0xa6707070);
        if (down && hot) g.renderOutline(x, y, 18, 18, 0xffffd991);
    }

    // Reuse the actual editor slots and their relative positions, including the four-pixel hotbar gap.
    record Panel(int x, int y, float scale) {
        // Create 6.0.10 embeds the pointer in rows 97..107 of its 176x108 inventory.
        private static final int HEIGHT = 100;

        static Panel fit(int width, int height) {
            int w = AllGuiTextures.PLAYER_INVENTORY.getWidth();
            float scale = Math.min(1f, Math.min(Math.max(1, width - 8) / (float) w, Math.max(1, height - 64) / (float) HEIGHT));
            return new Panel((int) ((width - w * scale) / 2), (int) (height - 32 - HEIGHT * scale), scale);
        }

        private int left(Slot slot) { return slot.x - 10; }
        private int top(Slot slot) { return slot.y - 88; }

        Slot hit(List<Slot> slots, double mx, double my) {
            double px = (mx - x) / scale, py = (my - y) / scale;
            for (int i = 1; i < slots.size(); i++) {
                Slot slot = slots.get(i);
                if (px >= left(slot) && px < left(slot) + 16 && py >= top(slot) && py < top(slot) + 16) return slot;
            }
            return null;
        }

        void render(GuiGraphics g, Font font, Component title, List<Slot> slots, int mx, int my) {
            Slot hover = hit(slots, mx, my);
            g.pose().pushPose();
            try {
                g.pose().translate(x, y, 240);
                g.pose().scale(scale, scale, 1);
                var texture = AllGuiTextures.PLAYER_INVENTORY;
                g.blit(texture.getLocation(), 0, 0, texture.getStartX(), texture.getStartY(), texture.getWidth(), HEIGHT);
                // Use a straight section of the original border across the base of the pointer.
                g.blit(texture.getLocation(), 43, 97, texture.getStartX() + 66, texture.getStartY() + 97, 18, 3);
                g.drawString(font, title, 8, 6, 0x404040, false);
                for (int i = 1; i < slots.size(); i++) {
                    Slot slot = slots.get(i);
                    var stack = slot.getItem();
                    if (stack.isEmpty()) continue;
                    int sx = left(slot), sy = top(slot);
                    g.renderItem(stack, sx, sy);
                    g.renderItemDecorations(font, stack, sx, sy);
                    if (slot == hover) g.fill(sx, sy, sx + 16, sy + 16, 210,
                            BuildSelection.selectable(stack) ? 0x75ffffff : 0x83503939);
                }
            } finally { g.pose().popPose(); }
            if (hover != null && hover.hasItem()) {
                g.pose().pushPose();
                try {
                    g.pose().translate(0, 0, 260);
                    g.renderTooltip(font, hover.getItem(), mx, my);
                } finally { g.pose().popPose(); }
            }
        }
    }
}
