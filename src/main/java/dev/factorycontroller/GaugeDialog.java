package dev.factorycontroller;

import java.util.ArrayList;
import java.util.List;

import org.lwjgl.glfw.GLFW;

import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition;
import com.simibubi.create.content.redstone.link.RedstoneLinkBlock;
import com.simibubi.create.foundation.gui.AllGuiTextures;
import com.simibubi.create.foundation.gui.AllIcons;
import dev.factorycontroller.FactorySnapshot.Cell;
import dev.factorycontroller.FactorySnapshot.Gauge;
import dev.factorycontroller.GaugeAction.Kind;
import dev.factorycontroller.GaugeControls.Area;
import dev.factorycontroller.GaugeControls.Frame;
import dev.factorycontroller.GaugeControls.Press;
import net.minecraft.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.network.chat.Component;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.neoforged.neoforge.network.PacketDistributor;

/** Local preview tools. The quantity slider is embedded, never installed as Minecraft.screen. */
final class GaugeDialog {
    private static final int GOLD = 0xffffcf7d, TEXT = 0xfff6ecda, DIM = 0xffc1bdca,
            DARK = 0xff1e1d27, GREEN = 0xffa4f6ad, RED = 0xffff9487;
    private enum Page { CLOSED, READING, NATIVE, PICK, RADIO, SAMPLE }
    private record Control(Area area, Runnable click) {}

    private final FactoryControllerMenu menu;
    private final FactoryPreview viewer;
    private final Font font;
    private final List<Control> controls = new ArrayList<>();
    private final int viewId;
    private FactorySnapshot drawn;
    private long revision = -1;
    private GaugeControls model;
    private Frame frame;
    private int lastX, lastY, mx, my, width, height, heldTicks;
    private Press press;
    private GaugeSlider slider;
    private Page page = Page.CLOSED;
    private FactoryPanelPosition target, source;
    private EmbeddedPanel embedded;
    private boolean moving;
    private long readDeadline;
    private boolean pickAfterSave;
    private int channel;
    private Kind pending;
    private Component hint, feedback;
    private long feedbackUntil;

    GaugeDialog(FactoryControllerMenu menu, FactoryPreview viewer, Font font) {
        this.menu = menu;
        this.viewer = viewer;
        this.font = font;
        viewId = menu.viewId;
    }

    private static Component text(String key, Object... args) {
        return Component.translatable("gui.factory_controller.ui." + key, args);
    }

    private static Component slotName(FactoryPanelPosition key) {
        return Component.translatable("gui.factory_controller.preview." + key.slot().getSerializedName());
    }

    private static Component itemName(Item item) { return item == Items.AIR ? text("unset") : PreviewMesh.itemName(item); }

    boolean sliding() { return slider != null; }
    boolean openingPicker() { return pending == Kind.PICK_FILTER; }

    static boolean needsPicker(FactorySnapshot.Gauge gauge) {
        return gauge != null && PanelGesture.tap(gauge) == PanelGesture.Tap.PICK_FILTER;
    }
    boolean active() { return sliding() || page != Page.CLOSED || pickAfterSave; }
    boolean modal() { return active() && page != Page.PICK; }

    void invalidate() {
        drawn = null;
        cancelGesture();
        controls.clear();
    }

    private void cancelGesture() {
        press = null;
        slider = null;
        heldTicks = 0;
    }

    private boolean validGesture() {
        return press != null && Minecraft.getInstance().isWindowActive() && ready() && press.revision() == revision;
    }

    void tick() {
        if (embedded != null && ready()) embedded.screen().tick();
        if (press == null) return;
        var mc = Minecraft.getInstance();
        if (!validGesture() || GLFW.glfwGetMouseButton(mc.getWindow().getWindow(), press.button()) != GLFW.GLFW_PRESS) {
            cancelGesture();
            return;
        }
        if (sliding()) {
            if (slider.width != width || slider.height != height) cancelGesture();
            else slider.tick();
            return;
        }
        if (page != Page.CLOSED || !press.opensSlider(heldTicks++, viewer.pointed(), model.gauge(press.key()))) return;
        if (model.template(press.key())) return; // Improve explicitly rejects value settings.
        try { slider = GaugeSlider.open(viewer.panel(press.key()), width, height); }
        catch (RuntimeException | LinkageError incompatible) {
            com.mojang.logging.LogUtils.getLogger().warn("Virtual value board unavailable", incompatible);
        }
        if (slider == null) { cancelGesture(); flash("changed"); }
    }

    private boolean current() {
        return menu.previewing && !menu.navigating && !viewer.showMaterials && menu.viewId == viewId
                && menu.preview != null && menu.getCarried().isEmpty()
                && GaugeControls.editable(menu.revision, menu.previewRevision, menu.previewFullRevision,
                        menu.running() || menu.preview.running());
    }

    boolean ready() { return current() && !viewer.building() && drawn == menu.preview && pending == null && revision == menu.previewRevision
            && (embedded == null || embedded.live(viewer.mirror(), target)); }

    net.minecraft.client.gui.screens.Screen child() { return embedded == null ? null : embedded.screen(); }

    void dispose() {
        invalidate();
        pending = null;
        pickAfterSave = false;
        show(Page.CLOSED);
    }

    private void show(Page next) {
        menu.addresses.cancel();
        controls.clear();
        cancelGesture();
        if (embedded != null) embedded.discard();
        embedded = null;
        feedback = null;
        page = next;
    }

    private void open(FactoryPanelPosition key) { open(key, false); }

    private void open(FactoryPanelPosition key, boolean shortClick) {
        if (key == null) return;
        target = key;
        moving = false;
        source = null;
        if (model.radio(key) != null) { show(Page.RADIO); return; }
        var gauge = model.gauge(key);
        if (gauge == null) { flash("changed"); return; }
        var tap = PanelGesture.tap(gauge);
        if (tap == PanelGesture.Tap.PICK_FILTER) { send(Kind.PICK_FILTER, 0); return; }
        if (tap == PanelGesture.Tap.REQUEST_FORM) {
            show(Page.READING);
            readDeadline = Util.getMillis() + 10000;
            var query = new AddressQuery(menu.containerId, viewId, revision, key, java.util.UUID.randomUUID());
            menu.addresses.begin(query);
            PacketDistributor.sendToServer(query);
            return;
        }
        openNative(gauge, shortClick, null);
    }

    private void finishRead() {
        var reply = menu.addresses.reply();
        if (Util.getMillis() >= readDeadline || !current() || menu.previewRevision != revision) {
            show(Page.CLOSED); flash("address_unavailable"); return;
        }
        if (reply == null || !ready()) return;
        var gauge = model.gauge(target);
        if (reply.address() == null || gauge == null || PanelGesture.tap(gauge) != PanelGesture.Tap.REQUEST_FORM || !reply.request().key().equals(target)
                || reply.request().revision() != revision || reply.request().view() != viewId) {
            show(Page.CLOSED); flash("address_unavailable"); return;
        }
        openNative(gauge, false, reply);
    }

    private void openNative(Gauge gauge, boolean shortClick, AddressQuery.Reply reply) {
        var key = gauge.key();
        show(Page.NATIVE);
        try {
            embedded = new EmbeddedPanel(viewer.mirror(), key);
            embedded.open(this, gauge, model.template(key), reply, shortClick, width, height);
        }
        catch (RuntimeException | LinkageError error) {
            com.mojang.logging.LogUtils.getLogger().warn("Could not open native virtual panel", error);
            show(Page.CLOSED); flash("changed");
        }
    }

    void clearNativeSample(net.minecraft.client.gui.screens.Screen origin) {
        if (origin != child() || page != Page.NATIVE || !ready()) return;
        send(Kind.FILTER, 0);
        show(Page.CLOSED);
    }

    void nativeResult(net.minecraft.client.gui.screens.Screen origin, NativeIntent intent, boolean pick, boolean unsupported) {
        nativeResult(origin, intent, pick, unsupported, null);
    }

    void nativeResult(net.minecraft.client.gui.screens.Screen origin, NativeIntent intent, boolean pick, boolean unsupported,
                      AddressQuery.Reply ticket) {
        if (origin != child() || page != Page.NATIVE || !ready()) return;
        if (unsupported) { show(Page.CLOSED); flash("changed"); return; }
        if (intent == null) { show(pick ? Page.PICK : Page.CLOSED); return; }
        var command = new GaugeAction(menu.containerId, viewId, revision, Kind.NATIVE, target, target, 0, -1, "", null, intent);
        if (command.fromForm() != (ticket != null)) { show(Page.CLOSED); flash("changed"); return; }
        pickAfterSave = pick;
        show(Page.CLOSED);
        pending = Kind.NATIVE;
        if (ticket == null) PacketDistributor.sendToServer(command);
        else PacketDistributor.sendToServer(new AddressQuery.Submit(ticket.request().nonce(), command));
    }

    boolean owns(PanelInteraction origin) {
        return embedded != null && embedded.owns(origin) && page == Page.NATIVE && ready()
                && origin.matches(viewer.mirror(), menu.containerId, viewId, revision, target);
    }

    void accept(PanelInteraction origin, AddressQuery.Submit submit, boolean pick, boolean move) {
        if (!owns(origin)) return;
        moving = move;
        if (submit == null) { show(pick ? Page.PICK : Page.CLOSED); return; }
        pickAfterSave = pick;
        show(Page.CLOSED);
        pending = submit.edit().kind();
        PacketDistributor.sendToServer(submit);
    }

    void clearPromises(PanelInteraction origin) {
        if (!owns(origin)) return;
        send(Kind.CLEAR_PROMISES, 0);
        show(Page.CLOSED);
    }

    void back() {
        if (embedded != null && ready()) { embedded.back(); return; }
        pickAfterSave = false;
        show(page == Page.SAMPLE ? Page.RADIO : Page.CLOSED);
    }

    void flash(String key) {
        feedbackUntil = Util.getMillis() + 2300;
        feedback = text(key);
    }

    void rejected() {
        cancelGesture();
        pickAfterSave = false;
        if (page == Page.PICK || page == Page.READING) show(Page.CLOSED);
        pending = null;
        controls.clear();
    }

    private void refresh() {
        if (!current()) {
            if (active() && (menu.running() || pending == null && menu.revision != revision)) {
                pickAfterSave = false;
                pending = null;
                show(Page.CLOSED);
                flash("changed");
            }
            return;
        }
        if (revision == menu.previewRevision) return; // A status-only frame must not discard typing.
        revision = menu.previewRevision;
        model = new GaugeControls(menu.preview);
        Kind sent = pending;
        pending = null;
        boolean pick = pickAfterSave;
        pickAfterSave = false;
        if (!active() && !pick && sent != Kind.ADDRESS && sent != Kind.CONFIGURE && sent != Kind.CLEAR_PROMISES && sent != Kind.NATIVE) return;
        // Keep drawing the old product until the new frame actually contains its destination.
        if (!model.acknowledged(sent, sent == Kind.MOVE ? source : target, menu.gaugeAckRevision, revision)) {
            show(Page.CLOSED); flash("changed"); return;
        }
        if (pick) show(Page.PICK);
        else if (sent == Kind.MODE || sent == Kind.CHANNEL) show(Page.RADIO);
        else show(Page.CLOSED);
        if (!pick) flash(sent == Kind.CLEAR_PROMISES ? "promises_cleared" : "saved");
    }

    private void send(Kind action, int value, int hotbar, String address) {
        if (!ready()) return;
        var command = GaugeControls.command(menu.containerId, menu.viewId, menu.previewRevision,
                action, target, source, value, hotbar, address);
        pending = action;
        controls.clear();
        PacketDistributor.sendToServer(command);
    }

    private void send(Kind action, int value) { send(action, value, -1, ""); }

    private void sample(int index) { channel = index; show(Page.SAMPLE); }

    private void choose(FactoryPanelPosition key) {
        if (key == null || !ready()) return;
        if (moving) {
            if (model.gauge(key) != null || model.radio(key) != null) { flash("move_virtual"); return; }
            source = key;
            send(Kind.MOVE, 0);
            return;
        }
        boolean radio = model.radio(key) != null;
        var product = model.gauge(target);
        String blocked = model.blocked(product, key, radio);
        if (blocked != null) { flash(blocked); return; }
        source = key;
        boolean linked = GaugeControls.connected(product, key, radio);
        if (radio) send(linked ? Kind.UNLINK : Kind.LINK, 0);
        else if (!linked) send(Kind.CONNECT, 1);
        else if (product.device() != null) send(Kind.DISCONNECT, 0);
        else flash("already_linked");
    }

    private FactoryPanelPosition pointed(double x, double y) {
        if ((int) x != lastX || (int) y != lastY) return null;
        if (page == Page.PICK && moving) {
            var hit = viewer.hit(x, y, drawn);
            var board = model.board(target);
            if (hit == null || board == null) return null;
            var pos = hit.cell().pos();
            if (hit.cell().state() != board.state()) {
                if (hit.face() != FactoryPanelBlock.connectedDirection(board.state())) return null;
                pos = pos.relative(hit.face());
            }
            return new FactoryPanelPosition(pos, FactoryPanelBlock.getTargetedSlot(pos, board.state(), hit.location()));
        }
        if (viewer.pointed() != null) return viewer.pointed();
        var hit = viewer.hit(x, y, drawn);
        if (hit == null) return null;
        if (hit.cell().state().getBlock() instanceof RedstoneLinkBlock) return GaugeControls.endpoint(hit.cell().pos());
        if (hit.cell().state().getBlock() instanceof FactoryPanelBlock || Templates.block(hit.cell().state())) {
            var pos = hit.cell().pos();
            var key = new FactoryPanelPosition(pos, FactoryPanelBlock.getTargetedSlot(pos, hit.cell().state(), hit.location()));
            return model.gauge(key) != null ? key : null;
        }
        return null;
    }

    boolean press(double x, double y, int button) {
        if (pickAfterSave || page == Page.READING) return true;
        if (sliding()) { cancelGesture(); return true; }
        cancelGesture();
        if (!modal()) {
            if (page == Page.PICK && button == 0 && FactoryPreview.back(width, x, y)) { back(); return true; }
            if (button == 1 || page == Page.PICK && button == 0) {
                if (ready()) {
                    var key = pointed(x, y);
                    if (key != null) press = new Press(x, y, button, key, revision);
                } else if (menu.running() && !viewer.showMaterials) flash("pause");
                return true;
            }
            return active();
        }
        if (child() != null) { if (ready()) child().mouseClicked(x, y, button); return true; }
        if (!ready() || button != 0 || frame == null) return true;
        int px = frame.localX(x), py = frame.localY(y);
        for (var control : controls) {
            if (!control.area.contains(px, py)) continue;
            Minecraft.getInstance().getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK, 1));
            control.click.run();
            break;
        }
        return true;
    }

    boolean drag(double x, double y, int button, double dx, double dy) {
        if (child() != null && ready()) child().mouseDragged(x, y, button, dx, dy);
        if (modal()) return true;
        if (press != null && press.button() == button) {
            if (!press.moved(x, y)) return true;
            cancelGesture();
        }
        return false;
    }

    void release(double x, double y, int button) {
        if (child() != null) { if (ready()) child().mouseReleased(x, y, button); return; }
        Press start = press;
        if (start == null || start.button() != button) return;
        var board = slider;
        boolean valid = validGesture();
        cancelGesture();
        if (!valid) return;
        if (board != null) {
            var settings = board.changed(x, y);
            if (settings != null) {
                target = start.key();
                var frame = model.gauge(target).device();
                if (frame == null) send(Kind.SETTINGS, GaugeAction.pack(settings));
                else if (frame.type().scroll() && ready()) {
                    var access = viewer.panel(target).getWorld().registryAccess();
                    var intent = NativePanelEdit.scroll(frame.type(), settings).intent(frame.type(), access);
                    show(Page.NATIVE);
                    nativeResult(null, intent, false, false);
                }
            }
            return;
        }
        if (start.moved(x, y)) return;
        if (page == Page.PICK) choose(start.key());
        else open(start.key(), start.button() == 1);
    }

    boolean scroll(double x, double y, double dx, double delta) {
        if (child() != null) { if (ready()) child().mouseScrolled(x, y, dx, delta); return true; }
        if (sliding()) {
            if (validGesture()) slider.mouseScrolled(lastX, lastY, 0, delta);
            else cancelGesture();
            return true;
        }
        cancelGesture();
        return modal();
    }

    void typed(char value, int modifiers) {
        if (child() != null && ready()) child().charTyped(value, modifiers);
    }

    boolean key(int key, int scanCode, int modifiers) {
        if (sliding()) {
            if (key == GLFW.GLFW_KEY_ESCAPE) cancelGesture();
            return true;
        }
        if (press != null && key == GLFW.GLFW_KEY_ESCAPE) { cancelGesture(); return true; }
        if (viewer.showMaterials) return false;
        if (!active()) {
            if (key != GLFW.GLFW_KEY_G) return false;
            if (ready()) open(viewer.selected() != null ? viewer.selected() : model.fallback());
            else if (menu.running()) flash("pause");
            return true;
        }
        if (child() != null) {
            if (key == GLFW.GLFW_KEY_ESCAPE) back();
            else if (ready()) child().keyPressed(key, scanCode, modifiers);
            return true;
        }
        if (key == GLFW.GLFW_KEY_ESCAPE) { back(); return true; }
        if (!ready()) return true;
        boolean enter = key == GLFW.GLFW_KEY_ENTER || key == GLFW.GLFW_KEY_KP_ENTER;
        if (page == Page.PICK) {
            if (enter) choose(viewer.selected());
            else if (key == GLFW.GLFW_KEY_LEFT || key == GLFW.GLFW_KEY_RIGHT || key == GLFW.GLFW_KEY_R) return false;
        } else if (page == Page.SAMPLE && key >= GLFW.GLFW_KEY_1 && key <= GLFW.GLFW_KEY_9)
            useSample(key - GLFW.GLFW_KEY_1);
        return true;
    }

    private static Item hotbar(int slot) { return Minecraft.getInstance().player.getInventory().getItem(slot).getItem(); }

    private void useSample(int slot) {
        if (hotbar(slot) != Items.AIR) send(Kind.CHANNEL, channel, slot, "");
    }

    void render(GuiGraphics g, int width, int height, int x, int y, float partial) {
        this.width = width;
        this.height = height;
        lastX = x;
        lastY = y;
        drawn = menu.preview;
        controls.clear();
        if (press != null && (!validGesture() || !sliding() && press.moved(x, y))) cancelGesture();
        refresh();
        if (page == Page.READING) {
            finishRead();
            if (page == Page.READING) { label(g, text("waiting"), 9, height - 21, width - 18, GOLD); return; }
        }
        if (sliding()) {
            slider.draw(g, x, y, partial);
            return;
        }
        if (feedbackUntil < Util.getMillis()) feedback = null;
        if (pickAfterSave) { label(g, text("waiting"), 9, height - 21, width - 18, GOLD); return; }
        if (embedded != null && !embedded.live(viewer.mirror(), target)) {
            show(Page.CLOSED);
            flash("changed");
            return;
        }
        var nativePage = child();
        if (nativePage != null) {
            if (nativePage.width != width || nativePage.height != height) nativePage.resize(Minecraft.getInstance(), width, height);
            g.pose().pushPose();
            try {
                g.pose().translate(0, 0, 175);
                nativePage.renderWithTooltip(g, x, y, partial);
                var gauge = model.gauge(target);
                if (gauge != null && !gauge.pattern().isEmpty()) pattern(g, gauge, x, y);
                if (feedback != null) label(g, feedback, 9, 8, width - 18, GOLD);
            } finally { g.pose().popPose(); }
            return;
        }
        if (!modal()) {
            if (feedback == null && page != Page.PICK) return;
            var message = feedback != null ? feedback : text(moving ? "move_virtual" : "pick_virtual");
            g.fill(4, height - 27, width - 4, height - 2, DARK);
            label(g, message, 9, height - 23, width - 18, GOLD);
            if (page == Page.PICK) label(g, product(), 9, height - 12, width - 18, TEXT);
            return;
        }
        frame = Frame.fit(width, height);
        mx = frame.localX(x);
        my = frame.localY(y);
        g.pose().pushPose();
        try {
            g.pose().translate(0, 0, 175);
            g.fill(0, 0, width, height, 0xbf11111b);
            g.pose().translate(frame.x(), frame.y(), 0);
            g.pose().scale(frame.scale(), frame.scale(), 1);
            int w = GaugeControls.WIDTH, h = GaugeControls.HEIGHT;
            g.fillGradient(0, 0, w, h, 0xff46434f, 0xff292933);
            g.fill(2, 2, w - 2, 24, DARK);
            g.fill(2, 24, w - 2, 25, 0xff9d7850);
            g.renderOutline(0, 0, w, h, 0xffb99562);
            g.renderOutline(1, 1, w - 2, h - 2, 0xff564638);
            AllIcons.I_MOVE_GAUGE.render(g, 7, 5);
            label(g, page == Page.RADIO ? text("radio", target.pos().toShortString()) : text("channel", channel + 1), 28, 9, 220, GOLD);
            hint = text("back");
            iconButton(g, 256, 4, AllIcons.I_CONFIG_BACK, hint, this::back);
            if (pending != null || !current()) {
                label(g, text("waiting"), 13, 89, 255, DIM);
                return;
            }
            if (page == Page.RADIO) radio(g, model.radio(target)); else drawSamples(g);
            g.fill(5, 173, w - 5, h - 5, DARK);
            label(g, feedback != null ? feedback : hint, 10, 177, 262, feedback != null ? GREEN : DIM);
        } finally {
            g.pose().popPose();
        }
    }

    // The native recipe search can find a different pattern, or none. Show the saved icons on demand.
    private void pattern(GuiGraphics g, Gauge gauge, int x, int y) {
        int columns = gauge.extraWidth() == 0 ? (int) Math.sqrt(gauge.pattern().size()) : gauge.extraWidth();
        int rows = gauge.pattern().size() / columns;
        int left = width - 40;
        g.fill(left, 4, width - 4, 20, DARK);
        g.drawCenteredString(font, columns + "×" + rows, width - 22, 8, GOLD);
        if (x < left || x >= width - 4 || y < 4 || y >= 20) return;
        g.pose().pushPose();
        try {
            float scale = Math.min(1f, Math.min((width - 10) / (columns * 18f), (height - 30) / (rows * 18f)));
            g.pose().translate(width - 6 - columns * 18 * scale, 23, 220);
            g.pose().scale(scale, scale, 1);
            g.fill(-2, -2, columns * 18 + 1, rows * 18 + 1, DARK);
            for (int i = 0; i < gauge.pattern().size(); i++) {
                int u = i % columns * 18, v = i / columns * 18;
                g.fill(u, v, u + 17, v + 17, 0xff555260);
                var item = gauge.pattern().get(i);
                if (item != Items.AIR) g.renderItem(item.getDefaultInstance(), u, v);
            }
        } finally { g.pose().popPose(); }
    }

    private Component product() {
        Gauge gauge = model.gauge(target);
        return text("product", target.pos().toShortString(), slotName(target), itemName(gauge.item()));
    }

    private static Component mode(Cell radio) {
        return text(radio.state().getValue(RedstoneLinkBlock.RECEIVER) ? "receiver" : "transmitter");
    }
    private void radio(GuiGraphics g, Cell radio) {
        hint = text("frequency");
        boolean receiver = radio.state().getValue(RedstoneLinkBlock.RECEIVER);
        label(g, text("mode", mode(radio)), 15, 36, 239, GOLD);
        button(g, 14, 52, 123, text("receiver"), receiver ? null : () -> send(Kind.MODE, 1));
        button(g, 143, 52, 123, text("transmitter"), receiver ? () -> send(Kind.MODE, 0) : null);
        for (int i = 0; i < 2; i++) {
            int index = i, y = 83 + i * 28;
            Item item = i == 0 ? radio.first() : radio.last();
            icon(g, item, 16, y + 1);
            label(g, itemName(item), 39, y + 5, 121, TEXT);
            button(g, 165, y, 101, text("channel", i + 1), () -> sample(index));
        }
        button(g, 143, 149, 123, text("done"), this::back);
    }

    private void drawSamples(GuiGraphics g) {
        hint = text("sample_tip");
        Item current = channel == 0 ? model.radio(target).first() : model.radio(target).last();
        icon(g, current, 17, 38);
        label(g, text("current", itemName(current)), 40, 42, 225, GOLD);
        label(g, text("hotbar"), 16, 68, 250, TEXT);
        for (int i = 0; i < 9; i++) {
            int index = i, x = 16 + 28 * i;
            var sample = Minecraft.getInstance().player.getInventory().getItem(i).copy();
            Item item = sample.getItem();
            Component summary = itemName(item).copy();
            var dye = sample.get(net.minecraft.core.component.DataComponents.DYED_COLOR);
            if (dye != null) summary = summary.copy().append(String.format(" #%06X", dye.rgb() & 0xffffff));
            var potion = sample.get(net.minecraft.core.component.DataComponents.POTION_CONTENTS);
            if (potion != null && potion.potion().isPresent())
                summary = summary.copy().append(" " + potion.potion().get().getRegisteredName());
            boolean hover = region(new Area(x, 84, 25, 25), summary, item == Items.AIR ? null : () -> {
                if (net.minecraft.world.item.ItemStack.isSameItemSameComponents(sample,
                        Minecraft.getInstance().player.getInventory().getItem(index))) useSample(index);
                else flash("changed");
            });
            g.fill(x, 84, x + 25, 109, DARK);
            g.renderOutline(x, 84, 25, 25, hover ? GOLD : 0xff6b6671);
            icon(g, item, x + 5, 89);
            g.drawString(font, Integer.toString(i + 1), x + 10, 113, hover ? GOLD : DIM, false);
        }
        button(g, 16, 143, 121, text("clear"), () -> send(Kind.CHANNEL, channel));
        button(g, 144, 143, 121, text("cancel"), this::back);
    }

    // Register exactly the regions just painted. No widgets are added to the underlying menu.
    private boolean region(Area box, Component help, Runnable action) {
        if (action != null) controls.add(new Control(box, action));
        if (!box.contains(mx, my)) return false;
        hint = help;
        return action != null;
    }

    private void button(GuiGraphics g, int x, int y, int w, Component name, Runnable click) {
        button(g, x, y, w, name, name, click);
    }

    private void button(GuiGraphics g, int x, int y, int w, Component name, Component help, Runnable click) {
        var texture = texture(x, y, w, help, click);
        int u = texture.getStartX(), v = texture.getStartY();
        // Stretch only the flat middle of Create's button, keeping both bevels at native size.
        g.blit(texture.location, x, y, u, v, 4, 18);
        g.blit(texture.location, x + 4, y, w - 8, 18, u + 4, v, 10, 18, 256, 256);
        g.blit(texture.location, x + w - 4, y, u + 14, v, 4, 18);
        String label = fit(name, w - 8);
        g.drawString(font, label, x + (w - font.width(label)) / 2, y + 5, click == null ? 0xffa6a1ad : TEXT);
    }

    private AllGuiTextures texture(int x, int y, int w, Component help, Runnable click) {
        boolean hover = region(new Area(x, y, w, 18), help, click);
        return click == null ? AllGuiTextures.BUTTON_DISABLED : hover ? AllGuiTextures.BUTTON_HOVER : AllGuiTextures.BUTTON;
    }

    private void iconButton(GuiGraphics g, int x, int y, AllIcons icon, Component help, Runnable click) {
        texture(x, y, 18, help, click).render(g, x, y);
        icon.render(g, x + 1, y + 1);
    }

    private String fit(Component name, int size) {
        String s = name.getString();
        return font.width(s) <= size ? s : font.plainSubstrByWidth(s, Math.max(0, size - font.width("…"))) + "…";
    }

    private void label(GuiGraphics g, Component value, int x, int y, int size, int color) {
        g.drawString(font, fit(value, size), x, y, color, false);
    }

    private static void icon(GuiGraphics g, Item item, int x, int y) {
        PreviewMesh.icon(g, item, x + 8, y + 8);
    }
}
