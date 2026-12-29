package dev.factorycontroller;

import java.util.List;

import org.lwjgl.glfw.GLFW;

import com.simibubi.create.AllItems;
import com.simibubi.create.foundation.gui.AllGuiTextures;
import com.simibubi.create.foundation.gui.AllIcons;
import com.simibubi.create.foundation.gui.menu.AbstractSimiContainerScreen;
import com.simibubi.create.foundation.gui.widget.IconButton;
import dev.factorycontroller.LayoutAction.Kind;
import net.createmod.catnip.gui.element.GuiGameElement;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.renderer.Rect2i;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.player.Inventory;
import net.neoforged.neoforge.network.PacketDistributor;

public final class FactoryControllerScreen extends AbstractSimiContainerScreen<FactoryControllerMenu> {
    private static final int ROW = 20;
    private int scroll;
    private EditBox name;
    private IconButton importButton;
    private IconButton powerButton;
    private IconButton viewButton;
    private FactoryPreview viewer;
    private FactoryPreview.Camera returnCamera;
    private String returnDraft;
    private GaugeDialog editor;
    private int canvasButton = -1;
    private PreviewTools.Stroke stroke;
    private ImportDialog plan;
    private boolean swallowRelease;
    private long confirmUntil;
    private long confirmVersion;
    private int confirmDelete = -1;
    private long renderedRevision = -1;
    private boolean renderedRunning;
    private int renderedScroll;
    private int buttonState = -1;
    private int noticeTicks;
    private String notice = "";

    public FactoryControllerScreen(FactoryControllerMenu menu, Inventory inventory, Component title) {
        super(menu, inventory, title);
        setWindowSize(AllGuiTextures.STOCK_KEEPER_CATEGORY.getWidth(),
                AllGuiTextures.STOCK_KEEPER_CATEGORY_HEADER.getHeight() + 4 * ROW
                        + AllGuiTextures.STOCK_KEEPER_CATEGORY_FOOTER.getHeight());
        scroll = Mth.clamp(menu.scroll, 0, maxScroll());
        // Read only the camera before the old screen releases its mesh. Never adopt the old
        // snapshot as an editable frame or reuse an unrelated picker's draft.
        if (menu.fromPicker != 0 && net.minecraft.client.Minecraft.getInstance().screen instanceof
                net.minecraft.client.gui.screens.inventory.AbstractContainerScreen<?> screen
                && screen.getMenu().containerId == menu.fromPicker) {
            var session = PickerSession.of(screen.getMenu());
            if (session != null && session.background instanceof FactoryControllerClient.PickerView view) {
                returnCamera = view.canvas().camera();
                if (view.originalName().equals(menu.names.getFirst())) returnDraft = view.draft();
            }
        }
    }

    private static Component text(String key) { return Component.translatable("gui.factory_controller." + key); }

    @Override protected void init() {
        cancelGesture();
        // A parent resize is not a preview exit. Keep the mirror and its detached form alive.
        renderedRevision = -1;
        buttonState = -1;
        super.init();
        if (menu.editing) {
            // Keep the stock keeper's anchor unless the inventory would fall off a short window.
            topPos = Math.max(6, Math.min(topPos, height - 197));
            String value = name == null ? (returnDraft == null ? menu.names.getFirst() : returnDraft) : name.getValue();
            name = new EditBox(font, leftPos + 47, topPos + 28, 124, 10, text("layout_name"));
            name.setBordered(false);
            name.setTextColor(0xffeeeeee);
            name.setMaxLength(LayoutBook.MAX_NAME);
            name.setValue(value);
            name.setFocused(false);
            addRenderableWidget(name);
            name.setHint(text("layout_name"));
            importButton = new IconButton(leftPos + 7, topPos + 59, AllIcons.I_SCHEMATIC);
            importButton.withCallback(this::importLayout);
            addRenderableWidget(importButton);
            viewButton = new IconButton(leftPos + 29, topPos + 59, AllIcons.I_VIEW_SCHEDULE);
            viewButton.setToolTip(text("preview"));
            viewButton.withCallback(this::openPreview);
            addRenderableWidget(viewButton);
            powerButton = new IconButton(leftPos + 51, topPos + 59, AllIcons.I_PLAY);
            powerButton.withCallback(() -> send(menu.running() ? Kind.PAUSE : Kind.START, 0, ""));
            addRenderableWidget(powerButton);
            updateButtons();
            if (menu.previewing && viewer == null) {
                viewer = new FactoryPreview();
                if (returnCamera != null) viewer.restore(returnCamera);
                returnCamera = null;
                editor = new GaugeDialog(menu, viewer, font);
            }
        }
        IconButton confirm = new IconButton(leftPos + 167, topPos + (menu.editing ? 59 : 106), AllIcons.I_CONFIRM);
        confirm.withCallback(this::onClose);
        addRenderableWidget(confirm);
    }

    private boolean confirming() {
        return confirmVersion == menu.revision && net.minecraft.Util.getMillis() < confirmUntil;
    }

    private void updateButtons() {
        int state = (menu.running() ? 1 : 0) | (menu.hasWorld() ? 2 : 0)
                | (menu.getSlot(0).hasItem() ? 4 : 0) | (menu.savedRow() ? 16 : 0);
        if (buttonState == state) return;
        buttonState = state;
        importButton.active = menu.getSlot(0).hasItem() && !menu.running();
        importButton.setToolTip(text(menu.running() ? "stop_first" : menu.hasWorld() ? "replace" : "import"));
        viewButton.active = menu.savedRow(); // A paid layout may become empty after its last block is removed.
        powerButton.active = menu.hasWorld() || menu.running();
        powerButton.setIcon(menu.running() ? AllIcons.I_PAUSE : AllIcons.I_PLAY);
        powerButton.setToolTip(text(menu.running() ? "pause" : "start"));
    }

    private void importLayout() {
        if (renderedRevision != menu.revision || !menu.getCarried().isEmpty() || menu.plan != null) return;
        send(Kind.IMPORT, 0, "");
    }

    private void review(Kind action) {
        if (plan != null && plan.showing(menu.plan)) plan.act(action, menu, packet -> PacketDistributor.sendToServer(packet));
    }

    @Override protected void containerTick() {
        super.containerTick();
        menu.updateLoading();
        // A later status message can replace the timeout notice before this tick. Still release the
        // preview and close its server-side view if the receiver has already aborted the transfer.
        if (viewer != null && !menu.previewing) leavePreview();
        if (viewer != null) {
            if (!minecraft.isWindowActive()) cancelGesture();
            viewer.tools.refresh(minecraft.player.getInventory(), menu.getStateId());
            editor.tick();
        }
        if (!menu.message.isBlank()) {
            notice = menu.message;
            menu.message = "";
            if (editor != null) editor.rejected();
            if (notice.equals("preview_failed") || notice.equals("preview_interrupted")) leavePreview();
            noticeTicks = 100;
        } else if (noticeTicks > 0) noticeTicks--;
        if (!menu.editing) scroll = Mth.clamp(scroll, 0, maxScroll());
    }

    private void openPreview() {
        if (!menu.getCarried().isEmpty() || menu.plan != null || !menu.savedRow()) return;
        name.setFocused(false);
        viewer = new FactoryPreview();
        menu.previewing = true;
        menu.expectPreview();
        menu.viewId++;
        editor = new GaugeDialog(menu, viewer, font);
        send(Kind.VIEW, menu.viewId, "");
    }

    private void leavePreview() {
        if (viewer == null) return;
        cancelGesture();
        if (editor != null) editor.dispose();
        viewer.close();
        viewer = null;
        editor = null;
        menu.previewing = false;
        menu.resetStream();
        send(Kind.BACK, menu.viewId, "");
    }

    @Override public void render(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
        if (menu.plan != null) {
            if (plan == null || !plan.showing(menu.plan)) {
                name.setFocused(false);
                noticeTicks = 0;
                plan = new ImportDialog(menu.plan);
            }
            plan.render(g, font, width, height, mouseX, mouseY, menu.hasWorld());
            return;
        }
        plan = null;
        if (viewer != null) {
            var tools = viewer.tools;
            if (!paused() && (tools.editing || tools.picking)) {
                tools.editing = tools.picking = false;
                cancelGesture();
            }
            boolean covered = editor.modal() || editor.openingPicker() || tools.picking;
            viewer.materialPercent = menu.materialPercent;
            viewer.render(g, width, height, covered ? -1 : mouseX, covered ? -1 : mouseY, menu.preview);
            editor.render(g, width, height, mouseX, mouseY, partialTick);
            if (!editor.active() && !editor.openingPicker()) {
                tools.render(g, font, width, height, mouseX, mouseY, viewer.showMaterials, paused());
                if (tools.picking) PreviewTools.Panel.fit(width, height).render(g, font, playerInventoryTitle, menu.slots, mouseX, mouseY);
            }
            int percent = menu.loadingPercent();
            if (!editor.active() && !viewer.showMaterials && (percent >= 0 || viewer.building())) {
                String progress = percent >= 0 ? Component.translatable("gui.factory_controller.receiving", percent).getString()
                        : text("building").getString();
                g.drawCenteredString(font, progress, width / 2, 21, 0xffffdf88);
            }
            if (noticeTicks > 0 && !notice.equals("imported")) {
                String msg = fit(text(notice).getString(), Math.max(12, width - 24));
                int x = (width - font.width(msg)) / 2;
                int y = editor.active() ? 6 : 32;
                g.pose().pushPose();
                try {
                    g.pose().translate(0, 0, 350);
                    g.fill(x - 4, y - 3, x + font.width(msg) + 4, y + 11, 0xee242333);
                    g.drawString(font, msg, x, y, 0xffcf99);
                } finally { g.pose().popPose(); }
            }
            return;
        }
        if (menu.editing) updateButtons();
        super.render(g, mouseX, mouseY, partialTick);
        renderedRevision = menu.revision;
        renderedRunning = menu.running();
        renderedScroll = scroll;
    }

    @Override public void removed() {
        // Both MenuScreens and NeoForge assign the next menu before setScreen removes this one.
        // Do not detach in the new screen constructor: an Opening event can still cancel the swap.
        var picker = minecraft.player == null ? null : PickerSession.of(minecraft.player.containerMenu);
        if (viewer != null && editor.openingPicker() && menu.preview != null && picker != null && picker.background == null) {
            if (picker.fluid != null) {
                var mirror = viewer.panel(picker.fluid);
                if (mirror != null && FluidGauges.fluid(mirror)) picker.menu.contentHolder = mirror;
            }
            picker.background = new FactoryControllerClient.PickerView(viewer, menu.preview, menu.names.getFirst(), name.getValue());
            viewer = null;
        }
        cancelGesture();
        if (editor != null) editor.dispose();
        if (viewer != null) viewer.close();
        viewer = null;
        editor = null;
        super.removed();
    }

    @Override protected void renderBg(GuiGraphics g, float partialTick, int mouseX, int mouseY) {
        int x = leftPos, y = topPos;
        AllGuiTextures.STOCK_KEEPER_CATEGORY_HEADER.render(g, x, y);
        for (int i = 0; i < 4; i++) AllGuiTextures.STOCK_KEEPER_CATEGORY.render(g, x, y + 18 + i * ROW);
        AllGuiTextures.STOCK_KEEPER_CATEGORY_FOOTER.render(g, x, y + 98);
        AllGuiTextures.STOCK_KEEPER_CATEGORY_SAYS.render(g, x + 186, y + 105);
        header(g, title, y + 4);
        if (!menu.editing) {
            renderList(g);
            return;
        }
        g.fillGradient(0, 0, width, height, 0xc0101010, 0xd0101010);
        AllGuiTextures.STOCK_KEEPER_CATEGORY_HEADER.render(g, x, y - 5);
        AllGuiTextures.STOCK_KEEPER_CATEGORY_EDIT.render(g, x, y + 13);
        AllGuiTextures.STOCK_KEEPER_CATEGORY_FOOTER.render(g, x, y + 51);
        header(g, text("edit_layout"), y - 1);
        String status = menu.faulted() ? "faulted" : menu.running() ? "running" : menu.hasWorld() ? "paused" : "empty_layout";
        g.drawString(font, fit(text(status).getString(), 87), x + 74, y + 64,
                menu.faulted() ? 0xff8474 : menu.running() ? 0xabf5ae : 0xffdf9d, true);
        renderPlayerInventory(g, x + 10, y + 88);
    }

    private void header(GuiGraphics g, Component label, int y) {
        g.drawString(font, label, leftPos + (imageWidth - font.width(label)) / 2, y, 0x3d3c48, false);
    }

    private String fit(String label, int pixels) {
        return font.width(label) <= pixels ? label : font.plainSubstrByWidth(label, pixels - font.width("…")) + "…";
    }

    private void renderList(GuiGraphics g) {
        int x = leftPos;
        int y = topPos + 25 - scroll;
        g.enableScissor(x + 3, topPos + 16, x + 187, topPos + 99);
        for (int i = 0; i < menu.names.size(); i++, y += ROW) {
            if (y + 18 <= topPos + 16 || y >= topPos + 99) continue;
            AllGuiTextures.STOCK_KEEPER_CATEGORY_ENTRY.render(g, x + 7, y);
            g.renderItem(AllItems.SCHEMATIC.asStack(), x + 21, y + 1);
            g.drawString(font, fit(label(i).getString(), 115), x + 42, y + 5, 0x656565, false);
            if (i > 0) AllGuiTextures.STOCK_KEEPER_CATEGORY_UP.render(g, x + 179, y + 2);
            if (i + 1 < menu.names.size()) AllGuiTextures.STOCK_KEEPER_CATEGORY_DOWN.render(g, x + 179, y + 11);
        }
        if (menu.names.size() < LayoutBook.MAX_ENTRIES) AllGuiTextures.STOCK_KEEPER_CATEGORY_NEW.render(g, x + 7, y);
        g.disableScissor();
    }

    private Component label(int row) {
        String value = menu.names.get(row);
        return value.isBlank() ? text("default_name") : Component.literal(value);
    }

    private int maxScroll() { return Math.max(0, ROW * menu.names.size() - 19); }

    record Hit(Kind kind, int row) {}

    // Rendering, hover and click use the same offset, including when the last row is only partly visible.
    static Hit hit(int x, int y, int scroll, int count) {
        if (y < 16 || y >= 99 || y + scroll < 25) return null;
        int row = (y + scroll - 25) / ROW, dy = (y + scroll - 25) % ROW;
        if (row >= count) return row == count && count < LayoutBook.MAX_ENTRIES && x >= 21 && x <= 36 && dy < 16
                ? new Hit(Kind.NEW, row) : null;
        if (x >= 179 && x < 187) {
            if (row > 0 && dy >= 2 && dy < 10) return new Hit(Kind.UP, row);
            if (row < count - 1 && dy >= 11 && dy < 19) return new Hit(Kind.DOWN, row);
        }
        if (dy >= 16 || x < 21 || x > 176) return null;
        return new Hit(x < 161 ? Kind.EDIT : Kind.DELETE, row);
    }

    @Override protected void renderForeground(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
        super.renderForeground(g, mouseX, mouseY, partialTick);
        GuiGameElement.of(FactoryController.FACTORY_CONTROLLER_ITEM.get().getDefaultInstance())
                .<GuiGameElement.GuiRenderBuilder>at(leftPos + 204, topPos + 92, -190).scale(3).render(g);
        if (noticeTicks > 0 || menu.importPercent >= 0) {
            int y = Math.max(1, topPos + (menu.editing ? 78 : -12));
            var status = menu.importPercent >= 0 ? Component.translatable("gui.factory_controller.preparing", menu.importPercent) : text(notice);
            String value = fit(status.getString(), Math.min(width - 10, 310));
            int x = leftPos + (imageWidth - font.width(value)) / 2;
            g.fill(x - 3, y - 1, x + font.width(value) + 3, y + 9, 0xee242333);
            g.drawString(font, value, x, y, notice.equals("imported") ? 0xa5f0a3 : 0xffcf99);
        }
        if (menu.editing) {
            if (hoveredSlot == menu.getSlot(0) && !hoveredSlot.hasItem() && menu.getCarried().isEmpty()) {
                g.renderComponentTooltip(font, List.of(text("blueprint_slot"), text("retain_tip").copy().withStyle(ChatFormatting.GRAY)), mouseX, mouseY);
            } else if (name.isMouseOver(mouseX, mouseY) && !name.isFocused()) {
                g.renderTooltip(font, text("layout_name"), mouseX, mouseY);
            }
            return;
        }
        Hit h = hit(mouseX - leftPos, mouseY - topPos, scroll, menu.names.size());
        if (h == null) return;
        if (h.kind == Kind.EDIT) {
            g.renderComponentTooltip(font, List.of(label(h.row),
                    text("edit_layout").copy().withStyle(ChatFormatting.GRAY)), mouseX, mouseY);
        } else {
            Component hint = switch (h.kind) {
                case NEW -> text("new_layout");
                case UP -> text("up");
                case DOWN -> text("down");
                default -> text(confirming() && confirmDelete == h.row ? "confirm_delete" : "delete");
            };
            g.renderTooltip(font, hint, mouseX, mouseY);
        }
    }

    private boolean paused() {
        return menu.preview != null && !menu.running() && !menu.preview.running();
    }

    private void cancelGesture() {
        canvasButton = -1;
        stroke = null;
        if (editor != null) editor.invalidate();
    }

    private void previewPress(double x, double y, int button) {
        if (editor.openingPicker()) return;
        var tools = viewer.tools;
        stroke = null;
        canvasButton = -1;
        if (tools.picking) {
            if (button == 0 && paused()) {
                var slot = PreviewTools.Panel.fit(width, height).hit(menu.slots, x, y);
                if (slot != null && slot.hasItem()) {
                    var next = BuildSelection.pick(minecraft.player.getInventory(), slot.getContainerSlot());
                    if (next.empty()) return;
                    tools.choice = next;
                }
            }
            tools.picking = false;
            return;
        }
        if (!editor.active()) {
            var control = PreviewTools.button(width, height, x, y, viewer.showMaterials);
            if (control != null) {
                if (button != 0) return;
                cancelGesture();
                switch (control) {
                    case MATERIALS -> viewer.showMaterials = !viewer.showMaterials;
                    case EDIT -> tools.editing = paused() && !tools.editing;
                    case PICK -> tools.picking = paused();
                }
                return;
            }
            if (button == 0 && FactoryPreview.back(width, x, y)) {
                if (viewer.showMaterials) viewer.showMaterials = false;
                else {
                    swallowRelease = true;
                    leavePreview();
                }
                return;
            }
        }
        if (viewer.showMaterials) return;
        canvasButton = button;
        if (!tools.editing) {
            boolean modal = editor.modal();
            if (editor.press(x, y, button)) noticeTicks = 0;
            if (modal && !editor.modal()) canvasButton = -1; // Never turn the GUI's Add click into a canvas gesture.
            return;
        }
        if (button < 0 || button > 2 || !editor.ready()) return;
        var hit = viewer.hit(x, y, menu.preview);
        if (hit != null) stroke = new PreviewTools.Stroke(x, y, button, menu.previewRevision, hit);
    }

    private void build(PreviewTools.Stroke click) {
        var tools = viewer.tools;
        if (!tools.editing || tools.picking || !editor.ready() || click.revision() != menu.previewRevision) return;
        var tool = click.button() == 0 ? LayoutAction.Tool.REMOVE
                : click.button() == 1 ? LayoutAction.Tool.PLACE : LayoutAction.Tool.REPLACE;
        var selected = BuildSelection.EMPTY;
        if (tool != LayoutAction.Tool.REMOVE) {
            selected = tools.choice = tools.choice.refresh(minecraft.player.getInventory());
            if (selected.empty()) {
                tools.picking = true;
                return;
            }
        }
        noticeTicks = 0;
        PacketDistributor.sendToServer(new LayoutAction.BlockEdit(menu.containerId, menu.viewId, click.revision(),
                click.hit().cell().pos(), click.hit().face(), tool, selected.slot(), selected.item(), click.hit().location()));
    }

    @Override public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (menu.plan != null || plan != null) {
            swallowRelease = true;
            if (button == 0) review(ImportDialog.hit(width, height, (int) mouseX, (int) mouseY));
            return true;
        }
        swallowRelease = false;
        if (viewer != null) {
            previewPress(mouseX, mouseY, button);
            return true;
        }
        if (menu.navigating) return true;
        // A server update or scroll can land between the last drawn frame and this click.
        if (renderedRevision != menu.revision || renderedScroll != scroll) return true;
        if (!menu.editing && button == 0) {
            Hit h = hit((int) mouseX - leftPos, (int) mouseY - topPos, scroll, menu.names.size());
            if (h != null) {
                Kind action = h.kind;
                if (action == Kind.DELETE && (!confirming() || confirmDelete != h.row)) {
                    confirmDelete = h.row;
                    confirmVersion = menu.revision;
                    confirmUntil = net.minecraft.Util.getMillis() + 3500;
                    return true;
                }
                confirmUntil = 0;
                if (hasShiftDown() && action == Kind.UP) action = Kind.TOP;
                if (hasShiftDown() && action == Kind.DOWN) action = Kind.BOTTOM;
                send(action, h.row, "");
                return true;
            }
        }
        // Do not swallow the confirmation widget or vanilla's inventory interactions.
        return super.mouseClicked(mouseX, mouseY, button);
    }

    @Override public boolean mouseScrolled(double mouseX, double mouseY, double dx, double dy) {
        if (menu.plan != null || plan != null) {
            if (plan != null) plan.scroll(dy);
            return true;
        }
        if (viewer != null) {
            if (viewer.tools.picking || editor.openingPicker()) return true;
            stroke = null;
            if (!editor.scroll(mouseX, mouseY, dx, dy)) viewer.zoom(dy);
            return true;
        }
        if (menu.editing) return super.mouseScrolled(mouseX, mouseY, dx, dy);
        scroll = Mth.clamp(scroll - (int) Math.round(dy * 12), 0, maxScroll());
        return true;
    }

    @Override public boolean mouseDragged(double x, double y, int button, double dx, double dy) {
        if (menu.plan != null || plan != null || swallowRelease) return true;
        if (viewer == null) return super.mouseDragged(x, y, button, dx, dy);
        if (viewer.showMaterials || viewer.tools.picking || canvasButton != button || editor.drag(x, y, button, dx, dy)) return true;
        if (stroke != null) {
            if (!stroke.moved(x, y)) return true;
            stroke = null; // Returning to the same pixel after a drag must never commit an edit.
        }
        if (button == 0) viewer.drag(dx, dy);
        else if (button == 1 || button == 2) viewer.pan(dx, dy);
        return true;
    }

    @Override public boolean mouseReleased(double x, double y, int button) {
        if (menu.plan != null || plan != null || swallowRelease) { swallowRelease = false; return true; }
        if (viewer == null) return super.mouseReleased(x, y, button);
        if (button != canvasButton && !editor.sliding()) return true;
        var click = stroke;
        stroke = null;
        canvasButton = -1;
        if (click != null && click.button() == button && !click.moved(x, y)) build(click);
        else if (!viewer.tools.editing) editor.release(x, y, button);
        return true;
    }

    @Override public boolean charTyped(char value, int modifiers) {
        if (menu.plan != null || plan != null) return true;
        if (viewer != null) editor.typed(value, modifiers);
        return viewer != null || menu.navigating || super.charTyped(value, modifiers);
    }

    @Override protected boolean hasClickedOutside(double x, double y, int left, int top, int button) {
        if (menu.editing && x >= left && x < left + imageWidth && y >= top - 5 && y < top + 196) return false;
        return super.hasClickedOutside(x, y, left, top, button);
    }

    @Override public boolean keyPressed(int key, int scanCode, int modifiers) {
        if (menu.navigating) return true;
        if (menu.plan != null || plan != null) {
            if (key == GLFW.GLFW_KEY_ESCAPE) review(Kind.CANCEL);
            else if (key == GLFW.GLFW_KEY_P) review(Kind.IMPORT);
            return true;
        }
        if (viewer != null) {
            if (editor.openingPicker() && key != GLFW.GLFW_KEY_ESCAPE) return true;
            if (viewer.tools.picking || viewer.showMaterials) {
                if (key == GLFW.GLFW_KEY_ESCAPE) {
                    viewer.tools.picking = false;
                    viewer.showMaterials = false;
                }
                return true;
            }
            if (!viewer.tools.editing && editor.key(key, scanCode, modifiers)) return true;
            stroke = null;
            if (key == GLFW.GLFW_KEY_ESCAPE) leavePreview();
            else if (key == GLFW.GLFW_KEY_R) viewer.reset();
            else if (key == GLFW.GLFW_KEY_LEFT) viewer.cycle(-1);
            else if (key == GLFW.GLFW_KEY_RIGHT) viewer.cycle(1);
            return true;
        }
        if (menu.editing && key == GLFW.GLFW_KEY_P && !name.isFocused() && !hasControlDown() && !hasAltDown()) {
            importLayout();
            return true;
        }
        if (menu.editing && (key == GLFW.GLFW_KEY_ENTER || key == GLFW.GLFW_KEY_KP_ENTER || key == GLFW.GLFW_KEY_ESCAPE)) {
            onClose();
            return true;
        }
        return super.keyPressed(key, scanCode, modifiers);
    }

    private void send(Kind kind, int row, String value) {
        if (menu.navigating) return;
        // Faults may stop a world without editing the row. Never interpret a click on Pause as Restart.
        if ((kind == Kind.START || kind == Kind.PAUSE)
                && (renderedRevision != menu.revision || renderedRunning != menu.running())) return;
        menu.navigating = !menu.editing || kind == Kind.DONE;
        PacketDistributor.sendToServer(new LayoutAction(menu.containerId, menu.revision, kind, row, scroll, value));
    }

    @Override public void onClose() {
        if (menu.navigating) return;
        if (menu.plan != null || plan != null) { review(Kind.CANCEL); return; }
        if (editor != null && editor.active()) { editor.back(); return; }
        if (viewer != null) { leavePreview(); return; }
        if (menu.editing) send(Kind.DONE, 0, name.getValue());
        else super.onClose();
    }

    // JEI places its search/config row from the container bounds even when extra areas
    // exclude the entire ingredient grid. Report the canvas, not the editor below it.
    private boolean fullCanvas() {
        return viewer != null || menu != null && (menu.previewing || menu.plan != null || plan != null);
    }

    @Override public int getGuiLeft() { return fullCanvas() ? 0 : super.getGuiLeft(); }
    @Override public int getGuiTop() { return fullCanvas() ? 0 : super.getGuiTop(); }
    @Override public int getXSize() { return fullCanvas() ? width : super.getXSize(); }
    @Override public int getYSize() { return fullCanvas() ? height : super.getYSize(); }

    @Override public List<Rect2i> getExtraAreas() {
        if (fullCanvas()) return List.of(new Rect2i(0, 0, width, height));
        return List.of(new Rect2i(leftPos + 192, topPos + 91, 48, 40));
    }
}
