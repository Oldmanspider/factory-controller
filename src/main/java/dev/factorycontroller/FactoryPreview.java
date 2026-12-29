package dev.factorycontroller;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.joml.Matrix4f;
import org.joml.Vector3f;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBehaviour;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock.PanelSlot;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition;
import com.simibubi.create.content.redstone.link.RedstoneLinkBlock;
import com.simibubi.create.foundation.gui.AllGuiTextures;
import com.simibubi.create.foundation.gui.AllIcons;
import dev.factorycontroller.FactorySnapshot.Cell;
import dev.factorycontroller.FactorySnapshot.Gauge;
import net.minecraft.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

/** The canvas projects server snapshots. Editing sends intentions only; never change the local mesh optimistically. */
final class FactoryPreview implements AutoCloseable {
    private static final int TOP = 30, FOOT = 28, INSET = 8;
    private static final int GOLD = 0xffffcc70, TEXT = 0xfff6ecda, DIM = 0xffafaebb, DARK = 0xff17171f;
    private static final int GREEN = 0xff8ce299, RED = 0xffff7367, BLUE = 0xff84d9ff;
    private static final PanelSlot[] SLOTS = PanelSlot.values();
    private final Font font = Minecraft.getInstance().font;
    private final PreviewMesh mesh = new PreviewMesh();
    private final Map<FactoryPanelPosition, Marker> byKey = new HashMap<>();
    private final List<Marker> markers = new ArrayList<>();
    private FactorySnapshot snapshot;
    private FactoryPanelPosition selected;
    private FactoryPanelPosition pointed;
    private float yaw, pitch, zoom, panX, panY, pointerX, pointerY;
    private boolean orient, recenter;
    private int lastX, lastY;
    private PreviewMesh.Hit hover;
    private FactorySnapshot rendered;
    private int materialScroll;
    boolean showMaterials;
    final PreviewTools tools = new PreviewTools();

    FactoryPreview() { reset(); }

    record Camera(float yaw, float pitch, float zoom, float panX, float panY, FactoryPanelPosition selected) {}
    Camera camera() { return new Camera(yaw, pitch, zoom, panX, panY, selected); }
    void restore(Camera camera) {
        yaw = camera.yaw; pitch = camera.pitch; zoom = camera.zoom;
        panX = camera.panX; panY = camera.panY; selected = camera.selected;
        orient = false;
    }

    FactoryPanelPosition pointed() { return showMaterials ? null : pointed; }
    FactoryPanelPosition selected() { return showMaterials ? null : selected; }
    FactoryPanelBehaviour panel(FactoryPanelPosition key) { return mesh.panel(key); }
    ClientFactoryLevel mirror() { return mesh.mirror(); }
    boolean building() { return mesh.building(); }

    static boolean back(int width, double x, double y) {
        return x >= width - 26 && x < width - 8 && y >= 6 && y < 24;
    }

    void reset() {
        yaw = -.55f;
        pitch = .46f;
        zoom = 1;
        panX = panY = pointerX = pointerY = 0;
        orient = true;
        recenter = false;
    }

    void drag(double dx, double dy) {
        yaw += (float) dx * .012f;
        pitch = Mth.clamp(pitch + (float) dy * .012f, -1.56f, 1.56f);
        orient = false;
    }

    void pan(double dx, double dy) {
        panX += (float) dx;
        panY += (float) dy;
    }

    void zoom(double delta) {
        if (showMaterials) {
            materialScroll = Math.max(0, materialScroll - (int) Math.signum(delta) * 3);
            return;
        }
        float next = Mth.clamp(zoom * (float) Math.pow(1.18, delta), .25f, 64f);
        // Keep the world point beneath the cursor fixed, not the center of an already-panned scene.
        panX = pointerX + (panX - pointerX) * next / zoom;
        panY = pointerY + (panY - pointerY) * next / zoom;
        zoom = next;
    }

    void cycle(int step) {
        Marker previous = byKey.get(selected);
        if (previous == null || markers.isEmpty()) return;
        selected = markers.get(Math.floorMod(previous.index + step, markers.size())).gauge.key();
        recenter = true;
    }

    private static Component text(String key, Object... args) {
        return Component.translatable("gui.factory_controller.preview." + key, args);
    }

    static final class Marker {
        final Gauge gauge;
        final int index;
        final Vector3f at = new Vector3f(), right = new Vector3f(), up = new Vector3f();

        Marker(Gauge gauge, int index) {
            this.gauge = gauge;
            this.index = index;
        }

        void project(PreviewMesh.Face face, Matrix4f camera) {
            camera.transformPosition(face.center(), at);
            right.set(.24f, 0, 0).rotateY(face.yaw());
            up.set(0, .24f, 0).rotateX(face.pitch()).rotateY(face.yaw());
            camera.transformDirection(right);
            camera.transformDirection(up);
        }

        // Invert the projected slot parallelogram before considering the map-scale halo.
        private boolean contains(int x, int y) {
            float dx = x - at.x, dy = y - at.y;
            float area = Math.abs(right.x * up.y - right.y * up.x);
            return area > 1e-6f && Math.abs(dx * up.y - dy * up.x) <= area
                    && Math.abs(dy * right.x - dx * right.y) <= area;
        }

        private float distanceSquared(int x, int y) {
            float dx = x - at.x, dy = y - at.y;
            return dx * dx + dy * dy;
        }

        boolean hit(int x, int y) { return contains(x, y) || distanceSquared(x, y) <= 12; }

        boolean preferredTo(Marker previous, int x, int y) {
            if (!hit(x, y)) return false;
            if (previous == null) return true;
            boolean exact = contains(x, y);
            if (exact != previous.contains(x, y)) return exact;
            float distance = distanceSquared(x, y), prior = previous.distanceSquared(x, y);
            return distance < prior || distance == prior && at.z > previous.at.z;
        }
    }

    private void update(FactorySnapshot view) {
        mesh.update(view);
        if (snapshot == view) return;
        boolean sameMarkers = snapshot != null && snapshot.gauges() == view.gauges()
                && snapshot.cells() instanceof SectionCells before && view.cells() instanceof SectionCells next
                && before.devices() == next.devices();
        snapshot = view;
        if (sameMarkers) return;
        markers.clear();
        byKey.clear();
        // Stable order even when the server rebuilds the snapshot from an unordered map.
        var sorted = new ArrayList<>(view.gauges());
        sorted.sort(Comparator.comparing((Gauge gauge) -> gauge.key().pos()).thenComparing(g -> g.key().slot()));
        for (Gauge gauge : sorted) {
            if (mesh.face(gauge.key()) == null) continue;
            Marker marker = new Marker(gauge, markers.size());
            markers.add(marker);
            byKey.put(gauge.key(), marker);
        }
        if (!byKey.containsKey(selected)) selected = markers.isEmpty() ? null : markers.getFirst().gauge.key();
    }

    private Matrix4f camera(float midX, float midY, float scale) {
        // GUI Y is down; positive Z points at the viewer. Compress only Z to stay in the GUI frustum.
        float depth = Math.min(scale, 380 / mesh.radius());
        return mesh.center(new Matrix4f().translation(midX + panX, midY + panY, 0)
                .scale(scale, -scale, depth).rotateX(pitch).rotateY(yaw));
    }

    void render(GuiGraphics g, int width, int height, int mouseX, int mouseY, FactorySnapshot view) {
        if (Minecraft.getInstance().level == null) view = null;
        hover = null;
        pointed = null;
        if (snapshot != null && (view == null || view.cells().isEmpty())) close();
        rendered = view;
        g.fillGradient(0, 0, width, height, 0xff373643, 0xff1f1f2b);
        boolean goBack = back(width, mouseX, mouseY);
        header(g, width, goBack, view);
        // Let baking and atlas reloads progress behind the materials sheet too.
        if (view != null && !view.cells().isEmpty()) update(view);
        if (view != null && showMaterials) {
            materials(g, width, height, view);
        } else if (view == null || view.cells().isEmpty()) {
            g.drawCenteredString(font, text(view == null ? "loading" : "empty"), width / 2, height / 2 - 4, DIM);
            if (view != null && mouseX >= INSET && mouseX < width - INSET && mouseY >= TOP && mouseY < height - FOOT) {
                lastX = mouseX;
                lastY = mouseY;
                hover = new PreviewMesh.Hit(new Cell(BlockPos.ZERO, Blocks.AIR.defaultBlockState()), Direction.UP);
            }
            if (view != null && !view.running()) buildHelp(g, width, height - FOOT);
        } else {
            scene(g, width, height, mouseX, mouseY, view);
        }
        if (goBack) g.renderTooltip(font, text(showMaterials ? "close_materials" : "back"), mouseX, mouseY);
    }

    PreviewMesh.Hit hit(double x, double y, FactorySnapshot current) {
        return !showMaterials && current == rendered && (int) x == lastX && (int) y == lastY ? hover : null;
    }

    int materialPercent = -1;
    private void materials(GuiGraphics g, int width, int height, FactorySnapshot view) {
        int left = Math.max(INSET, width / 2 - 150), right = width - left;
        int rows = Math.max(1, (height - TOP - 40) / 19);
        var list = view.materials();
        materialScroll = Mth.clamp(materialScroll, 0, Math.max(0, list.size() - rows));
        var amounts = text("amounts");
        int heading = right - font.width(amounts);
        label(g, text("materials"), left, TOP + 4, heading - left - 6, GOLD);
        g.drawString(font, amounts, heading, TOP + 4, DIM, false);
        if (materialPercent >= 0) {
            label(g, text("counting", materialPercent), left, TOP + 28, right - left, GOLD);
            g.fill(left, TOP + 44, right, TOP + 47, 0xff31313c);
            g.fill(left, TOP + 44, left + (right - left) * materialPercent / 100, TOP + 47, GOLD);
            return;
        }
        if (list.isEmpty()) label(g, text("no_materials"), left, TOP + 28, right - left, DIM);
        for (int i = materialScroll; i < Math.min(list.size(), materialScroll + rows); i++) {
            var line = list.get(i);
            int y = TOP + 19 + 19 * (i - materialScroll);
            g.fill(left, y, right, y + 18, (i & 1) == 0 ? 0xff272730 : 0xff31313c);
            PreviewMesh.icon(g, line.item(), left + 11, y + 9);
            String count = line.paid() + " / " + line.required();
            int x = right - 5 - font.width(count);
            label(g, PreviewMesh.itemName(line.item()), left + 23, y + 5, x - left - 28, TEXT);
            g.drawString(font, count, x, y + 5, line.paid() == line.required() ? GREEN : GOLD);
        }
        label(g, text("materials_help"), left, height - 15, right - left, DIM);
    }

    private void header(GuiGraphics g, int width, boolean hot, FactorySnapshot view) {
        g.fill(0, 0, width, TOP - 3, 0xff21212b);
        g.fill(0, TOP - 3, width, TOP - 2, 0xff947252);
        AllIcons.I_MOVE_GAUGE.render(g, INSET, 7);
        int right = width - 56;
        if (view != null) {
            Component status = text(view.running() ? "running" : "paused");
            int x = right - font.width(status);
            g.drawString(font, status, x, 11, view.running() ? GREEN : GOLD, false);
            right = x - 10;
        }
        label(g, text("title"), 29, 11, right - 29, GOLD);
        (hot ? AllGuiTextures.BUTTON_HOVER : AllGuiTextures.BUTTON).render(g, width - 26, 6);
        AllIcons.I_CONFIG_BACK.render(g, width - 25, 7);
    }

    private void scene(GuiGraphics g, int width, int height, int mx, int my, FactorySnapshot view) {
        int bottom = height - FOOT;
        int inspector = markers.isEmpty() ? 0 : Mth.clamp(width / 3, 122, 168);
        int left = width - INSET - inspector;
        int right = left - (inspector == 0 ? 0 : 6);
        float midX = (INSET + right) / 2f, midY = (TOP + bottom) / 2f;
        boolean inside = mx >= INSET && mx < right && my >= TOP && my < bottom;
        pointerX = inside ? mx - midX : 0;
        pointerY = inside ? my - midY : 0;
        float scale = Math.max(1, Math.min(right - INSET, bottom - TOP) - 12) * .5f * zoom / mesh.radius();
        if (orient && selected != null) {
            var face = mesh.face(selected);
            yaw = -face.yaw() - .33f;
            pitch = Math.abs(face.pitch()) > 1 ? -face.pitch() * .65f : .32f;
            orient = false;
        }
        Matrix4f camera = camera(midX, midY, scale);
        if (recenter && selected != null) {
            var target = camera.transformPosition(mesh.face(selected).center(), new Vector3f());
            panX += midX - target.x;
            panY += midY - target.y;
            camera = camera(midX, midY, scale);
            recenter = false;
        }
        boolean moved = mx != lastX || my != lastY;
        lastX = mx; lastY = my;
        Marker under = null;
        for (Marker marker : markers) {
            marker.project(mesh.face(marker.gauge.key()), camera);
            if (inside && marker.preferredTo(under, mx, my)) under = marker;
        }
        if (under != null) {
            pointed = under.gauge.key();
            if (moved) selected = pointed;
        }
        Marker active = byKey.get(selected);
        if (active != null) {
            float factor = Math.min(1, (bottom - TOP) / 178f);
            g.pose().pushPose();
            try {
                g.pose().translate(left, TOP, 0);
                g.pose().scale(factor, factor, 1);
                active = inspect(g, active, (int) (inspector / factor), (int) ((bottom - TOP) / factor),
                        (mx - left) / factor, (my - TOP) / factor, moved);
            } finally {
                g.pose().popPose();
            }
        }
        g.enableScissor(INSET, TOP, right, bottom);
        try {
            grid(g, right, bottom, midX, midY);
            mesh.draw(g, camera, INSET, TOP, right, bottom);
            if (active != null || !mesh.poweredLinks().isEmpty()) overlay(g, active, scale, view.running(), camera);
            if (inside) {
                hover = mesh.pick(camera, mx, my);
                if (hover != null && !building() && !view.running() && tools.editing) outline(g, camera, hover);
                else if (under == null && hover != null) probe(g, hover.cell(), right, bottom);
            }
            g.flush();
        } finally {
            g.disableScissor();
        }
        g.renderOutline(INSET - 1, TOP - 1, right - INSET + 2, bottom - TOP + 2, 0xff55515c);
        if (!building() && !view.running() && tools.editing) {
            buildHelp(g, width, bottom);
        } else {
            label(g, text("summary", view.cells().size(), markers.size(), view.gameTime(), Math.round(zoom * 100)),
                    INSET, bottom + 4, width - 64, DIM);
            label(g, text(view.running() ? "controls" : "edit_controls"), INSET, bottom + 16, width - 64, TEXT);
        }
    }

    private void buildHelp(GuiGraphics g, int width, int bottom) {
        var choice = tools.choice;
        var target = hover == null ? "—" : hover.cell().pos().toShortString();
        label(g, text("selection", choice.empty() ? text("pick") : PreviewMesh.itemName(choice.item()), target),
                INSET, bottom + 4, width - 64, GOLD);
        label(g, text(tools.editing ? "build" : "edit_controls"), INSET, bottom + 16, width - 64, TEXT);
    }

    // Gauge lights are visible through walls. Edits target the nearest cell, not a hidden light.
    private void outline(GuiGraphics g, Matrix4f camera, PreviewMesh.Hit hit) {
        var pen = new Pen(g);
        var pos = hit.cell().pos();
        var state = hit.cell().state();
        var face = hit.face();
        if (!(state.getBlock() instanceof FactoryPanelBlock) && tools.choice.item() instanceof BlockItem item
                && item.getBlock() instanceof FactoryPanelBlock panel) {
            pos = pos.relative(face);
            state = BuildSelection.mount(panel.defaultBlockState(), face);
        }
        var p = mesh.local(pos);
        if (state.getBlock() instanceof FactoryPanelBlock) {
            var pose = new PoseStack();
            pose.translate(p.getX(), p.getY(), p.getZ());
            PreviewMesh.orientSlot(pose, state, FactoryPanelBlock.getTargetedSlot(pos, state, hit.location()));
            var transform = new Matrix4f(camera).mul(pose.last().pose());
            outline(pen, transform.transformPosition(0, 0, 1.5f / 16, new Vector3f()),
                    transform.transformDirection(.25f, 0, 0, new Vector3f()),
                    transform.transformDirection(0, .25f, 0, new Vector3f()));
            return;
        }
        var n = face.step();
        var u = face.getAxis() == Direction.Axis.Y ? Direction.EAST.step() : Direction.UP.step();
        var v = new Vector3f(n).cross(u);
        var center = new Vector3f(p.getX() + .5f, p.getY() + .5f, p.getZ() + .5f).fma(.5f, n);
        camera.transformPosition(center);
        camera.transformDirection(u).mul(.5f);
        camera.transformDirection(v).mul(.5f);
        outline(pen, center, u, v);
    }

    private static void outline(Pen pen, Vector3f center, Vector3f u, Vector3f v) {
        for (int sign = -1; sign <= 1; sign += 2) {
            float x = center.x + sign * u.x, y = center.y + sign * u.y;
            pen.line(x - v.x, y - v.y, x + v.x, y + v.y, 1.6f, GREEN);
            x = center.x + sign * v.x;
            y = center.y + sign * v.y;
            pen.line(x - u.x, y - u.y, x + u.x, y + u.y, 1.6f, GREEN);
        }
    }

    private void grid(GuiGraphics g, int right, int bottom, float midX, float midY) {
        g.fillGradient(INSET, TOP, right, bottom, 0xff232530, 0xff333544);
        var pen = new Pen(g);
        for (float x = midX % 20; x < right; x += 20) pen.line(x, TOP, x, bottom, .7f, 0x12c4d0e8);
        for (float y = midY % 20; y < bottom; y += 20) pen.line(INSET, y, right, y, .7f, 0x12c4d0e8);
        g.flush();
    }

    private void overlay(GuiGraphics g, Marker active, float scale, boolean running, Matrix4f camera) {
        var pen = new Pen(g);
        var light = new Vector3f();
        for (Vector3f pos : mesh.poweredLinks()) {
            camera.transformPosition(pos, light);
            pen.dot(light.x, light.y, 3.5f, 0x95d82b37);
            pen.dot(light.x, light.y, 1.5f, 0xffffa598);
        }
        if (active == null) {
            g.flush();
            return;
        }
        float phase = running ? Util.getMillis() % 1500 / 1500f : .5f;
        for (BlockPos link : active.gauge.links()) {
            var at = mesh.linkCenter(link);
            if (at == null) continue;
            camera.transformPosition(at, light);
            pen.line(light.x, light.y, active.at.x, active.at.y, 1.25f, RED);
            pen.ring(light.x, light.y, 3.25f, RED);
        }
        for (FactoryPanelPosition key : active.gauge.inputs()) {
            Marker source = byKey.get(key);
            if (source == null) continue;
            Vector3f a = source.at, b = active.at;
            pen.line(a.x, a.y, b.x, b.y, 3, 0xb8181520);
            pen.line(a.x, a.y, b.x, b.y, 1.25f, GOLD);
            pen.dot(Mth.lerp(phase, a.x, b.x), Mth.lerp(phase, a.y, b.y), 1.75f, TEXT);
        }
        // Deliberately draw status lights through walls. They double as targets for buried panels.
        for (Marker marker : markers) {
            float x = marker.at.x, y = marker.at.y;
            if (scale > 26) {
                x += (marker.right.x - marker.up.x) * .72f;
                y += (marker.right.y - marker.up.y) * .72f;
            }
            float size = Mth.clamp(scale * .04f, 1.1f, 3.5f);
            pen.dot(x, y, size + .85f, DARK);
            pen.dot(x, y, size, color(marker.gauge));
        }
        Vector3f c = active.at, r = active.right, u = active.up;
        if (scale < 23) {
            pen.ring(c.x, c.y, 5, GOLD);
        } else {
            for (int i = -1; i <= 1; i += 2) {
                float x = c.x + i * r.x, y = c.y + i * r.y;
                pen.line(x - u.x, y - u.y, x + u.x, y + u.y, 1.4f, GOLD);
                x = c.x + i * u.x; y = c.y + i * u.y;
                pen.line(x - r.x, y - r.y, x + r.x, y + r.y, 1.4f, GOLD);
            }
        }
        g.flush();
        if (scale >= 18) {
            for (int i = 0; i < active.gauge.inputs().size(); i++) {
                Marker source = byKey.get(active.gauge.inputs().get(i));
                if (source == null || source.at.distanceSquared(active.at) < 30 * 30) continue;
                int x = Math.round(Mth.lerp(.40f, source.at.x, active.at.x));
                int y = Math.round(Mth.lerp(.40f, source.at.y, active.at.y));
                String count = "×" + active.gauge.inputAmounts().get(i);
                int half = font.width(count) / 2;
                g.fill(x - half - 2, y - 6, x + half + 2, y + 5, 0xe51b1b28);
                g.drawString(font, count, x - half, y - 4, GOLD, false);
            }
        }
    }

    /** A single GUI batch for all the projected status lights, links and outlines. */
    private record Pen(VertexConsumer vertices, Matrix4f pose) {
        Pen(GuiGraphics g) { this(g.bufferSource().getBuffer(RenderType.gui()), g.pose().last().pose()); }

        void point(float x, float y, int color) { vertices.addVertex(pose, x, y, 0).setColor(color); }

        void line(float x, float y, float x2, float y2, float width, int color) {
            float dx = x2 - x, dy = y2 - y, length = Mth.sqrt(dx * dx + dy * dy);
            if (length < .001f) return;
            float ox = -dy * width / (2 * length), oy = dx * width / (2 * length);
            point(x - ox, y - oy, color); point(x + ox, y + oy, color);
            point(x2 + ox, y2 + oy, color); point(x2 - ox, y2 - oy, color);
        }

        void dot(float x, float y, float r, int color) {
            point(x - r, y - r, color); point(x - r, y + r, color);
            point(x + r, y + r, color); point(x + r, y - r, color);
        }

        void ring(float x, float y, float r, int color) {
            line(x - r, y - r, x + r, y - r, 1, color); line(x - r, y + r, x + r, y + r, 1, color);
            line(x - r, y - r, x - r, y + r, 1, color); line(x + r, y - r, x + r, y + r, 1, color);
        }
    }

    private Marker inspect(GuiGraphics g, Marker active, int width, int height, float mx, float my, boolean moved) {
        g.fillGradient(0, 0, width, height, 0xff373440, 0xff282730);
        g.renderOutline(0, 0, width, height, 0xff756553);
        BlockPos board = active.gauge.key().pos();
        for (PanelSlot slot : SLOTS) {
            int x = 7 + 23 * (1 - slot.xOffset), y = 33 + 23 * (1 - slot.yOffset);
            Marker marker = byKey.get(new FactoryPanelPosition(board, slot));
            if (marker != null && mx >= x && mx < x + 22 && my >= y && my < y + 22) {
                pointed = marker.gauge.key();
                if (moved) {
                    active = marker;
                    selected = pointed;
                }
            }
        }
        for (PanelSlot slot : SLOTS) {
            int x = 7 + 23 * (1 - slot.xOffset), y = 33 + 23 * (1 - slot.yOffset);
            Marker marker = byKey.get(new FactoryPanelPosition(board, slot));
            g.fill(x, y, x + 22, y + 22, DARK);
            g.renderOutline(x, y, 22, 22, marker == active ? GOLD : 0xff625d68);
            if (marker == null) continue;
            g.fill(x + 2, y + 18, x + 20, y + 20, color(marker.gauge));
            var icon = marker.gauge.device() == null ? marker.gauge.item() : NativePanelRender.icon(mesh.mirror(), marker.gauge);
            PreviewMesh.icon(g, icon, x + 11, y + 10);
        }
        Gauge gauge = active.gauge;
        if (gauge.device() != null) {
            var info = NativePanelRender.readout(mesh.mirror(), gauge);
            if (info == null) {
                label(g, Component.translatable("gui.factory_controller.ui.changed"), 7, 86, width - 14, RED);
                return active;
            }
            label(g, PreviewMesh.itemName(info.icon()), 7, 7, width - 14, TEXT);
            label(g, Component.literal(board.toShortString()), 7, 19, width - 14, DIM);
            label(g, text(gauge.key().slot().getSerializedName()), 58, 36, width - 62, GOLD);
            label(g, Component.literal((active.index + 1) + " / " + markers.size()), 58, 66, width - 62, DIM);
            label(g, Component.literal(gauge.device().name()), 7, 86, width - 14, GOLD);
            label(g, info.value(), 7, 102, width - 14, TEXT);
            label(g, text("inputs", gauge.inputs().size()), 7, 150, width - 14, GOLD);
            label(g, text("browse"), 7, height - 14, width - 14, DIM);
            return active;
        }
        label(g, gauge.item() == Items.AIR ? text("unset") : PreviewMesh.itemName(gauge.item()),
                7, 7, width - 14, TEXT);
        label(g, Component.literal(board.toShortString()), 7, 19, width - 14, DIM);
        label(g, text(gauge.key().slot().getSerializedName()), 58, 36, width - 62, GOLD);
        // Keep the distinction between stock and incoming coverage visible even at minimum GUI width.
        Component state = text(status(gauge));
        float fit = Math.min(1, (width - 62f) / Math.max(1, font.width(state)));
        g.pose().pushPose();
        try {
            g.pose().translate(58, 51, 0);
            g.pose().scale(fit, fit, 1);
            g.drawString(font, state, 0, 0, color(gauge), false);
        } finally {
            g.pose().popPose();
        }
        label(g, Component.literal((active.index + 1) + " / " + markers.size()), 58, 66, width - 62, DIM);
        row(g, gauge, "stock", gauge.stock(), width, 86, GREEN);
        if (!Templates.block(mesh.mirror().getBlockState(board))) {
            row(g, gauge, "target", gauge.target(), width, 99, TEXT);
            row(g, gauge, "in_transit", gauge.promised(), width, 112, BLUE);
        } else row(g, gauge, "recipe_output", gauge.output(), width, 99, TEXT);
        g.fill(7, 126, width - 7, 130, DARK);
        if (gauge.target() > 0) {
            float unit = (width - 14f) / gauge.target();
            int stock = Mth.clamp(Math.round(gauge.stock() * unit), 0, width - 14);
            int total = Mth.clamp(Math.round((gauge.stock() + (float) gauge.promised()) * unit), stock, width - 14);
            g.fill(7, 126, 7 + stock, 130, GREEN);
            g.fill(7 + stock, 126, 7 + total, 130, BLUE);
        }
        label(g, text(gauge.powered() ? "powered" : "unpowered"), 7, 137, width - 14, gauge.powered() ? RED : DIM);
        if (gauge.restocker() && gauge.missingAddress()) label(g, text("missing_address"), 7, 150, width - 14, RED);
        else label(g, text("inputs", gauge.inputs().size()), 7, 150, width - 14, GOLD);
        label(g, text("browse"), 7, height - 14, width - 14, DIM);
        return active;
    }

    static String status(Gauge gauge) {
        // Restockers are deliberately not ticked. A saved satisfied/waiting flag cannot resume them.
        if (gauge.restocker()) return "restocker";
        if (gauge.missingAddress()) return "missing_address";
        if (gauge.powered()) return "locked";
        if (gauge.waiting()) return "waiting";
        if (gauge.target() == 0) return "passive";
        if (gauge.satisfied()) return "satisfied";
        return gauge.promisedSatisfied() ? "promised" : "short";
    }

    static int color(Gauge gauge) {
        var frame = gauge.device();
        if (frame != null) return switch (frame.type().path) {
            case "led" -> frame.output() == 0 ? DIM : 0xff000000 | frame.output();
            case "counter" -> frame.mode() > 0 && frame.output() >= frame.mode() ? GREEN : DIM;
            default -> frame.output() != 0 ? GREEN : DIM;
        };
        return switch (status(gauge)) {
            case "restocker" -> 0xffc6a3f4;
            case "missing_address" -> 0xffff935c;
            case "locked" -> RED;
            case "waiting" -> 0xffa0accb;
            case "promised" -> BLUE;
            case "passive" -> DIM;
            case "satisfied" -> GREEN;
            default -> GOLD;
        };
    }

    private void probe(GuiGraphics g, Cell hit, int right, int bottom) {
        if (hit == null || hit.state().getBlock() instanceof FactoryPanelBlock) return;
        BlockState state = hit.state();
        Component value = state.getBlock().getName();
        if (state.getBlock() instanceof RedstoneLinkBlock)
            value = text(state.getValue(RedstoneLinkBlock.RECEIVER) ? "receiver" : "transmitter");
        Component detail = Component.literal(hit.pos().toShortString());
        if (state.hasProperty(BlockStateProperties.POWER))
            detail = text("power", state.getValue(BlockStateProperties.POWER));
        else if (state.is(Blocks.REDSTONE_BLOCK)) detail = text("power", 15);
        else if (state.hasProperty(BlockStateProperties.POWERED))
            detail = text(state.getValue(BlockStateProperties.POWERED) ? "powered" : "unpowered");
        else if (state.hasProperty(BlockStateProperties.LIT))
            detail = text(state.getValue(BlockStateProperties.LIT) ? "lit" : "unlit");
        g.fill(INSET + 3, bottom - 29, right - 3, bottom - 3, 0xd8191923);
        label(g, value, INSET + 7, bottom - 25, right - INSET - 14, TEXT);
        label(g, detail, INSET + 7, bottom - 14, right - INSET - 14, SectionCells.signal(state) ? RED : DIM);
    }

    private void row(GuiGraphics g, Gauge gauge, String key, int amount, int width, int y, int color) {
        String value = gauge.fluid() != null ? FluidDisplay.format(new net.minecraft.world.item.ItemStack(gauge.item()), amount)
                : Integer.toString(amount);
        int x = width - 7 - font.width(value);
        label(g, text(key), 7, y, x - 10, DIM);
        g.drawString(font, value, x, y, color, false);
    }

    private void label(GuiGraphics g, Component label, int x, int y, int width, int color) {
        if (width < 6) return;
        if (font.width(label) <= width) g.drawString(font, label, x, y, color, false);
        else g.drawString(font, font.plainSubstrByWidth(label.getString(), width - font.width("…")) + "…", x, y, color, false);
    }

    @Override public void close() {
        try {
            mesh.close();
        } finally {
            snapshot = rendered = null;
            hover = null;
            pointed = selected = null;
            byKey.clear();
            markers.clear();
            reset();
        }
    }
}
