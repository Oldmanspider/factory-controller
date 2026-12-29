package dev.factorycontroller;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.lwjgl.opengl.GL11;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexBuffer;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.logging.LogUtils;
import com.mojang.math.Axis;
import com.simibubi.create.AllPartialModels;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBehaviour;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock.PanelSlot;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelModel;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelRenderer;
import com.simibubi.create.content.redstone.link.RedstoneLinkBlock;
import com.simibubi.create.content.redstone.link.RedstoneLinkFrequencySlot;
import com.simibubi.create.foundation.blockEntity.behaviour.ValueBoxRenderer;
import com.simibubi.create.foundation.blockEntity.behaviour.filtering.FilteringBehaviour;
import dev.factorycontroller.ClientFactoryLevel.Skin;
import dev.factorycontroller.FactorySnapshot.Cell;
import dev.factorycontroller.FactorySnapshot.Gauge;
import dev.factorycontroller.PreviewSections.Layer;
import dev.factorycontroller.PreviewSections.Pass;
import net.createmod.catnip.render.CachedBuffers;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.block.model.ItemOverrides;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.client.resources.model.SimpleBakedModel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.util.RandomSource;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.client.model.data.ModelData;
import net.neoforged.neoforge.client.model.pipeline.VertexConsumerWrapper;

/** One canvas owns its mirror and atlas-backed VBOs. No tickers, world dispatch or unreviewed item renderers. */
final class PreviewMesh implements AutoCloseable {
    private static final Direction[] SIDES = Direction.values();
    private static final long BAKE_NANOS = 3_000_000L;
    private static final int LIGHT = LightTexture.FULL_BRIGHT, OVERLAY = OverlayTexture.NO_OVERLAY;
    private final Minecraft mc = Minecraft.getInstance();
    private final RandomSource random = RandomSource.create();
    private ClientFactoryLevel mirror;
    private final Map<Layer, VertexBuffer> buffers = new HashMap<>();
    private final LinkedHashSet<Layer> pending = new LinkedHashSet<>();
    private Bake active;
    private record Slot(FactoryPanelPosition key, Skin skin, BlockState state) {}
    private record Devices(List<Cell> radios, List<Slot> slots) {
        Devices() { this(new ArrayList<>(), new ArrayList<>()); }
    }
    private Map<BlockPos, Devices> devices = Map.of();
    private final Map<FactoryPanelPosition, Face> faces = new HashMap<>();
    private final Map<FactoryPanelPosition, Component> counts = new HashMap<>();
    private final Map<Layer, List<Gauge>> displays = new HashMap<>();
    private final List<Vector3f> poweredLinks = new ArrayList<>();
    private final Set<BlockState> broken = new HashSet<>();
    private SectionCells cells;
    private FactorySnapshot snapshot;
    private BakedModel atlasGeneration;
    private final Set<BlockState> fallbackBodies = new HashSet<>();
    private BlockPos origin = BlockPos.ZERO;
    private float cx, cy, cz, radius;

    /** Relative to an integer origin so even a layout near a world border keeps sub-block precision. */
    record Face(Vector3f center, float yaw, float pitch, Item item, boolean bulb) {}

    Face face(FactoryPanelPosition key) { return faces.get(key); }
    ClientFactoryLevel mirror() { return mirror; }
    FactoryPanelBehaviour panel(FactoryPanelPosition key) {
        return mirror != null && mirror.behaviour(key) instanceof FactoryPanelBehaviour panel ? panel : null;
    }
    boolean building() { return active != null || !pending.isEmpty(); }
    List<Vector3f> poweredLinks() { return poweredLinks; }
    Vector3f linkCenter(BlockPos pos) {
        if (mirror == null) return null;
        var state = mirror.getBlockState(pos);
        if (!(state.getBlock() instanceof RedstoneLinkBlock)) return null;
        var facing = state.getValue(RedstoneLinkBlock.FACING);
        return new Vector3f(pos.getX() - origin.getX() + .5f - .25f * facing.getStepX(),
                pos.getY() - origin.getY() + .5f - .25f * facing.getStepY(),
                pos.getZ() - origin.getZ() + .5f - .25f * facing.getStepZ());
    }
    float radius() { return radius; }
    Matrix4f center(Matrix4f camera) { return camera.translate(-cx, -cy, -cz); }

    // Pick cells, not collision shapes: querying arbitrary shapes may ask a level for a block entity.
    record Hit(Cell cell, Direction face, Vec3 location) {
        Hit(Cell cell, Direction face) { this(cell, face, Vec3.atCenterOf(cell.pos())); }
    }

    BlockPos local(BlockPos pos) { return pos.subtract(origin); }

    Hit pick(Matrix4f camera, int mouseX, int mouseY) {
        return PreviewSections.pick(cells, origin, camera, mouseX, mouseY);
    }

    static Hit pick(List<Cell> cells, BlockPos origin, Matrix4f camera, int mouseX, int mouseY) {
        Hit hit = PreviewSections.pick(SectionCells.of(cells), origin, camera, mouseX, mouseY);
        // Legacy callers passing an ordinary list expect the original Cell instance. The live
        // renderer always picks against its persistent SectionCells index via the overload above.
        if (hit == null || cells instanceof SectionCells) return hit;
        for (Cell source : cells) if (source.pos().equals(hit.cell().pos())) return new Hit(source, hit.face(), hit.location());
        return hit;
    }

    void update(FactorySnapshot view) {
        if (mc.level == null || view == null || view.cells().isEmpty()) {
            close();
            return;
        }
        // ModelManager is long lived, but replaces this model (and every atlas UV) on F3+T.
        BakedModel generation = mc.getModelManager().getMissingModel();
        if (mirror == null || !mirror.belongsTo(mc.level) || generation != atlasGeneration) {
            close();
            mirror = new ClientFactoryLevel(mc.level);
            atlasGeneration = generation;
        }
        long deadline = System.nanoTime() + BAKE_NANOS;
        if (snapshot != view) {
            mirror.update(view, mc.level.registryAccess());
            SectionCells previous = cells;
            BlockPos previousOrigin = origin;
            cells = mirror.cells();
            if (cells != previous) {
                var box = cells.bounds();
                origin = new BlockPos(box.minX(), box.minY(), box.minZ());
                cx = box.getXSpan() * .5f;
                cy = box.getYSpan() * .5f;
                cz = box.getZSpan() * .5f;
                radius = (float) Math.sqrt(cx * cx + cy * cy + cz * cz);
                for (Layer layer : PreviewSections.changes(previous, cells))
                    invalidate(layer, layer.presentIn(cells));
            }
            if (previous == null || previous.devices() != cells.devices() || snapshot.gauges() != view.gauges()
                    || !origin.equals(previousOrigin)) updateDevices(view);
            snapshot = view;
        }
        // Keep making progress on stable snapshots. A single complex model or GL upload may overrun.
        if (!building()) return;
        do {
            if (active == null) active = new Bake(pending.removeFirst());
            try {
                if (!active.advance(deadline)) break;
                active.upload();
            } catch (UnsupportedPanelModel unsupported) {
                // Discard the entire CPU batch before trying parts; never append fallback quads.
                fallbackBodies.add(unsupported.state);
                pending.addFirst(active.layer);
                LogUtils.getLogger().debug("Using preview parts for {}", unsupported.state, unsupported);
            } catch (RuntimeException | Error unexpected) {
                cancel();
                throw unexpected;
            }
            cancel();
        } while (building() && System.nanoTime() - deadline < 0);
    }

    private void cancel() {
        var cancelled = active;
        active = null;
        if (cancelled != null) cancelled.memory.close();
    }

    private void invalidate(Layer layer, boolean present) {
        if (active != null && active.layer.equals(layer)) cancel();
        if (present) {
            if (layer.pass() == Pass.DEVICES) pending.addFirst(layer);
            else pending.add(layer);
        } else {
            pending.remove(layer);
            var old = buffers.remove(layer);
            if (old != null) old.close();
        }
    }

    // Faces and light overlays are cheap and must match the latest snapshot immediately, even
    // while a board's actual VBO is queued. Skin deliberately excludes stock and other counters.
    private void updateDevices(FactorySnapshot view) {
        var next = new HashMap<BlockPos, Devices>();
        poweredLinks.clear();
        faces.clear();
        counts.clear();
        displays.clear();
        for (Cell cell : cells.devices()) {
            if (!(cell.state().getBlock() instanceof RedstoneLinkBlock)) continue;
            next.computeIfAbsent(SectionCells.origin(cell.pos()), p -> new Devices()).radios.add(cell);
            if (cell.state().getValue(RedstoneLinkBlock.POWERED)) poweredLinks.add(linkCenter(cell.pos()));
        }
        PoseStack pose = new PoseStack();
        for (Gauge gauge : view.gauges()) {
            var key = gauge.key();
            BlockPos pos = key.pos();
            BlockState state = mirror.getBlockState(pos);
            if (!(state.getBlock() instanceof FactoryPanelBlock) && !Templates.block(state)) continue;
            Skin skin = mirror.skin(gauge);
            var panel = mirror.behaviour(key);
            if (gauge.device() != null && skin.nativeSlot())
                displays.computeIfAbsent(new Layer(SectionCells.origin(pos), Pass.DEVICES), k -> new ArrayList<>()).add(gauge);
            if (panel != null && gauge.item() != Items.AIR) {
                var count = countLabel(panel);
                if (count != null) counts.put(key, count);
            }
            next.computeIfAbsent(SectionCells.origin(pos), p -> new Devices()).slots.add(new Slot(key, skin, state));
            pose.pushPose();
            translate(pose, pos, origin);
            filterPose(pose, mirror, key, state, gauge.device() == null ? panel : null);
            var center = pose.last().pose().getTranslation(new Vector3f());
            faces.put(key, new Face(center, FactoryPanelBlock.getYRot(state), FactoryPanelBlock.getXRot(state),
                    skin.item(), skin.bulb()));
            pose.popPose();
        }
        for (BlockPos base : devices.keySet())
            if (!next.containsKey(base)) invalidate(new Layer(base, Pass.DEVICES), false);
        next.forEach((base, group) -> {
            if (!group.equals(devices.get(base))) invalidate(new Layer(base, Pass.DEVICES), true);
        });
        devices = next;
    }

    private static void translate(PoseStack pose, BlockPos pos, BlockPos base) {
        pose.translate(pos.getX() - base.getX(), pos.getY() - base.getY(), pos.getZ() - base.getZ());
    }

    static Component countLabel(com.simibubi.create.foundation.blockEntity.behaviour.filtering.FilteringBehaviour panel) {
        if (!(panel.getWorld() instanceof ClientFactoryLevel) || !panel.isActive() || !panel.isCountVisible()) return null;
        try { return panel.getCountLabelForValueBox(); }
        catch (RuntimeException | LinkageError unavailable) { return null; }
    }

    // Dynamic text shares the mesh's depth buffer. It must be drawn before the GUI overlay clears depth.
    // Use Create's styled label, not ItemValueBox's camera/outline pass or a stock string rebuilt by us.
    private void drawCounts(GuiGraphics g, Matrix4f camera, int left, int top, int right, int bottom) {
        var at = new Vector3f();
        var transform = new Matrix4f();
        for (var entry : counts.entrySet()) {
            var face = faces.get(entry.getKey());
            if (face == null) continue;
            camera.transformPosition(face.center(), at);
            transform.set(camera).translate(face.center()).rotateY(face.yaw()).rotateX(face.pitch());
            float x = transform.m00(), y = transform.m01(), u = transform.m10(), v = transform.m11();
            float area = y * u - x * v;
            if (area <= 0) continue;
            float extentX = .26f * (Math.abs(x) + Math.abs(u)), extentY = .26f * (Math.abs(y) + Math.abs(v));
            if (at.x + extentX < left || at.x - extentX > right || at.y + extentY < top || at.y - extentY > bottom) continue;
            if (area * .0098f * .0098f < .135f) continue;
            int width = mc.font.width(entry.getValue());
            if (width == 0) continue;
            float unit = Math.min(.0098f, .43f / width);
            if (unit * unit * area < .135f) continue; // Less than about three logical pixels high.
            transform.translate(0, -.13f, .045f).scale(unit, -unit, .001f);
            mc.font.drawInBatch(entry.getValue(), -width / 2f, 0, 0xffffffff, true,
                    new Matrix4f(g.pose().last().pose()).mul(transform), g.bufferSource(),
                    net.minecraft.client.gui.Font.DisplayMode.NORMAL, 0, LIGHT);
        }
        g.bufferSource().endBatch();
    }

    private void bakeCell(BufferBuilder out, PoseStack pose, BlockPos base, Cell cell, int exposed) {
        BlockState state = cell.state();
        if (broken.contains(state)) return;
        BlockPos pos = cell.pos();
        pose.pushPose();
        try {
            if (state.getRenderShape() != RenderShape.MODEL) return;
            translate(pose, pos, base);
            BakedModel model = mc.getBlockRenderer().getBlockModel(state);
            long seed = state.getSeed(pos);
            for (Direction side : SIDES) {
                if ((exposed & 1 << side.ordinal()) != 0) emit(out, pose, model, state, side, seed);
            }
            emit(out, pose, model, state, null, seed);
            if (state.getBlock() instanceof RedstoneLinkBlock) {
                channel(out, pose, cell, true);
                channel(out, pose, cell, false);
            }
        } catch (RuntimeException | LinkageError unsupported) {
            // A mod model may require private ModelData. Never fall back to a live world/BE lookup.
            broken.add(state);
        } finally {
            pose.popPose();
        }
    }

    private void channel(BufferBuilder out, PoseStack pose, Cell cell, boolean first) {
        Item icon = first ? cell.first() : cell.last();
        if (icon == Items.AIR) return;
        pose.pushPose();
        try {
            // Use Create's two value-box transforms, but never construct a LinkBehaviour or dispatch a BEWLR.
            new RedstoneLinkFrequencySlot(first).transform(mirror, cell.pos(), cell.state(), pose);
            pose.mulPose(Axis.YP.rotationDegrees(180));
            pose.translate(0, 0, .05f);
            pose.scale(.51f, .51f, .08f);
            item(out, pose, icon);
        } finally {
            pose.popPose();
        }
    }

    private void emit(BufferBuilder out, PoseStack pose, BakedModel model, BlockState state, Direction side, long seed) {
        random.setSeed(seed);
        emit(out, pose, state, model.getQuads(state, side, random, ModelData.EMPTY, null));
    }

    private void emit(BufferBuilder out, PoseStack pose, BlockState state, List<BakedQuad> quads) {
        for (BakedQuad quad : quads) {
            int tint = quad.isTinted() ? mc.getBlockColors().getColor(state, null, null, quad.getTintIndex()) : -1;
            float light = !quad.isShade() ? 1 : switch (quad.getDirection()) {
                case UP -> 1f;
                case DOWN -> .56f;
                case NORTH, SOUTH -> .86f;
                case WEST, EAST -> .72f;
            };
            out.putBulkData(pose.last(), quad, (tint >> 16 & 255) * light / 255f,
                    (tint >> 8 & 255) * light / 255f, (tint & 255) * light / 255f, 1, LIGHT, OVERLAY);
        }
    }

    private static final class UnsupportedPanelModel extends RuntimeException {
        final BlockState state;
        UnsupportedPanelModel(BlockState state, Throwable cause) { super(cause); this.state = state; }
    }

    private void bakeSlot(BufferBuilder out, PoseStack pose, BlockPos base, Set<BlockPos> baked, Slot slot) {
        var key = slot.key;
        var skin = slot.skin;
        BlockPos pos = key.pos();
        BlockState state = slot.state;
        pose.pushPose();
        translate(pose, pos, base);
        boolean body = false, light = false;
        if (skin.nativeSlot() && !fallbackBodies.contains(state)) {
            try {
                // The model owns the entire board. Overlay transforms still belong to each slot.
                if (baked.add(pos)) nativeBoard(out, pose, pos, state);
                body = true;
                if (skin.bulb()) light = nativeLight(out, pose, state, panel(key), skin);
            } catch (RuntimeException | LinkageError incompatible) {
                throw new UnsupportedPanelModel(state, incompatible);
            }
        }
        if (skin.device() != null && (!skin.device().stock() || !body)) {
            // Never substitute a stock filter, price icon or bulb on a custom device.
            pose.popPose();
            return;
        }
        if (!body || skin.bulb() && !light) {
            pose.pushPose();
            orientSlot(pose, state, key.slot());
            parts(out, pose, state, skin, !body);
            pose.popPose();
        }
        if (skin.item() != Items.AIR) {
            var panel = mirror.behaviour(key);
            filterPose(pose, mirror, key, state, panel);
            if (!FluidGauges.proxy(skin.item()) || !FluidDisplay.renderFilter(panel, pose, type -> out, LIGHT))
                item(out, pose, skin.item(), ItemDisplayContext.FIXED);
        }
        pose.popPose();
    }

    // Start in block coordinates, not the partial model's frame. This also handles Improve's slot type.
    static void filterPose(PoseStack pose, ClientFactoryLevel level, FactoryPanelPosition key,
                           BlockState state, FilteringBehaviour panel) {
        if (panel != null && panel.getWorld() == level && panel.getSlotPositioning() != null) {
            panel.getSlotPositioning().transform(level, key.pos(), state, pose);
            return;
        }
        // Missing mirror or non-filter device: keep the local marker without consulting a real BE.
        orientSlot(pose, state, key.slot());
        pose.translate(0, 0, 1.5f / 16);
        pose.mulPose(Axis.YP.rotationDegrees(180));
        pose.scale(.5f, .5f, .5f);
    }

    static void orientSlot(PoseStack pose, BlockState state, PanelSlot slot) {
        pose.translate(.5f, .5f, .5f);
        pose.mulPose(Axis.YP.rotation(FactoryPanelBlock.getYRot(state)));
        pose.mulPose(Axis.XP.rotation(FactoryPanelBlock.getXRot(state)));
        // Equivalent to Create's centered Y(180), X(90 + pitch), Y(yaw) slot transform.
        pose.translate(.25f - .5f * slot.xOffset, .5f * slot.yOffset - .25f, -.5f);
    }

    private void nativeBoard(BufferBuilder out, PoseStack pose, BlockPos pos, BlockState state) {
        var board = mirror.getBlockEntity(pos);
        if (!DeviceLifetime.live(mirror, board, pos, state) || state.getRenderShape() != RenderShape.MODEL)
            throw new IllegalStateException("Missing preview model source");
        var model = mc.getBlockRenderer().getBlockModel(state);
        if (model == atlasGeneration || model.isCustomRenderer()) throw new IllegalStateException("Not a static board");
        ModelData data = model.getModelData(mirror, pos, state, board.getModelData());
        long seed = state.getSeed(pos);
        random.setSeed(seed);
        var quads = model.getQuads(state, null, random, data, RenderType.solid());
        // Improve 1.4.5 asks Flywheel for createimp:panel; its shipped part is actually
        // block/template_panel/panel. Never treat a missing-model cube as a valid slot.
        if (Templates.block(state) && (quads.isEmpty() || quads.stream().anyMatch(q ->
                q.getSprite().contents().name().equals(net.minecraft.client.renderer.texture.MissingTextureAtlasSprite.getLocation())))) {
            templateBody(out, pose, pos, state);
            return;
        }
        boolean empty = quads.isEmpty();
        emit(out, pose, state, quads);
        // Create's wrapper never returns sided quads. Other blocks can be ordinary sided models.
        if (model.getClass() != FactoryPanelModel.class) for (var face : SIDES) {
            random.setSeed(seed);
            var sided = model.getQuads(state, face, random, data, RenderType.solid());
            empty &= sided.isEmpty();
            emit(out, pose, state, sided);
        }
        if (empty) throw new IllegalStateException("Empty factory board model");
    }

    private void templateBody(BufferBuilder out, PoseStack pose, BlockPos pos, BlockState state) {
        var part = mc.getModelManager().getModel(FactoryControllerClient.TEMPLATE_BODY);
        if (part == atlasGeneration || part.isCustomRenderer()) throw new IllegalStateException("Missing template panel part");
        random.setSeed(state.getSeed(pos));
        var quads = part.getQuads(state, null, random, ModelData.EMPTY, null);
        if (quads.isEmpty()) throw new IllegalStateException("Empty template panel part");
        int count = 0;
        for (var slot : PanelSlot.values()) {
            if (mirror.behaviour(new FactoryPanelPosition(pos, slot)) == null) continue;
            pose.pushPose();
            try {
                orientSlot(pose, state, slot);
                pose.mulPose(Axis.XP.rotationDegrees(90));
                pose.mulPose(Axis.YP.rotationDegrees(180));
                pose.translate(-.25f, 0, -.25f);
                emit(out, pose, state, quads);
                count++;
            } finally { pose.popPose(); }
        }
        if (count == 0) throw new IllegalStateException("Missing template slots");
    }

    private boolean nativeLight(BufferBuilder out, PoseStack pose, BlockState state, FactoryPanelBehaviour panel, Skin skin) {
        // No real address in the mirror! A redacted restocker could otherwise display a spurious fault.
        if (skin.red() != (panel.redstonePowered || panel.isMissingAddress())) return false;
        var partial = skin.red() ? AllPartialModels.FACTORY_PANEL_RED_LIGHT : AllPartialModels.FACTORY_PANEL_LIGHT;
        var cached = CachedBuffers.partial(partial, state);
        if (cached.isEmpty()) return false;
        // The full BER calls camera-sensitive LinkRenderer and dispatches custom item renderers. Only
        // run the static bulb pass: local pose, constant light, no world lighting or animated additive pass.
        cached.reset();
        try {
            FactoryPanelRenderer.renderBulb(panel, 0, pose, type -> out, LIGHT, OVERLAY);
        } finally {
            cached.reset();
        }
        return true;
    }

    private static final class TemplatePart {
        static final dev.engine_room.flywheel.lib.model.baked.PartialModel MODEL = resolve();
        private static dev.engine_room.flywheel.lib.model.baked.PartialModel resolve() {
            try {
                return (dev.engine_room.flywheel.lib.model.baked.PartialModel) Class.forName(Templates.ROOT + "Model")
                        .getField("TEMPLATE_PANEL").get(null);
            } catch (ReflectiveOperationException | LinkageError error) { return AllPartialModels.FACTORY_PANEL; }
        }
    }

    private void parts(BufferBuilder out, PoseStack pose, BlockState state, Skin skin, boolean body) {
        pose.pushPose();
        try {
            pose.mulPose(Axis.XP.rotationDegrees(90));
            pose.mulPose(Axis.YP.rotationDegrees(180));
            pose.translate(-.25f, 0, -.25f);
            if (body) {
                var panel = Templates.block(state) ? TemplatePart.MODEL : skin.restocker()
                        ? (skin.bulb() ? AllPartialModels.FACTORY_PANEL_RESTOCKER_WITH_BULB : AllPartialModels.FACTORY_PANEL_RESTOCKER)
                        : (skin.bulb() ? AllPartialModels.FACTORY_PANEL_WITH_BULB : AllPartialModels.FACTORY_PANEL);
                mc.getBlockRenderer().getModelRenderer().renderModel(pose.last(), out, state, panel.get(),
                        1, 1, 1, LIGHT, OVERLAY, ModelData.EMPTY, RenderType.solid());
            }
            if (skin.bulb()) {
                var light = skin.red() ? AllPartialModels.FACTORY_PANEL_RED_LIGHT : AllPartialModels.FACTORY_PANEL_LIGHT;
                mc.getBlockRenderer().getModelRenderer().renderModel(pose.last(), out, state, light.get(),
                        1, 1, 1, LIGHT, OVERLAY, ModelData.EMPTY, RenderType.translucent());
            }
        } catch (RuntimeException | LinkageError unavailable) {
            // Keep the filter, pick face and status overlay if the resource pack also lacks a part.
        } finally {
            pose.popPose();
        }
    }

    static Component itemName(Item item) {
        try {
            return Component.literal(item.getDescription().getString());
        } catch (RuntimeException | LinkageError unavailable) {
            return Component.literal(String.valueOf(BuiltInRegistries.ITEM.getKey(item)));
        }
    }

    /** Centered 15 px icon shared by the inspector and both material lists. */
    static void icon(GuiGraphics g, Item item, int x, int y) {
        if (item == Items.AIR) return;
        if (FluidGauges.proxy(item) && FluidDisplay.icon(g, new ItemStack(item), x - 8, y - 8)) return;
        var pose = g.pose();
        pose.pushPose();
        try {
            pose.translate(x, y, 12);
            pose.scale(15, -15, 15);
            var type = RenderType.entityCutoutNoCull(InventoryMenu.BLOCK_ATLAS);
            item(g.bufferSource().getBuffer(type), pose, item);
            g.bufferSource().endBatch(type);
        } finally {
            pose.popPose();
        }
    }

    // In 1.21.1 ItemRenderer.renderModelLists writes complete vertices via VertexConsumer.putBulkData.
    // Stage them until every quad succeeds: a broken mod tint/model must not corrupt the next GUI batch.
    private record IconVertex(float x, float y, float z, int color, float u, float v, int overlay, int light,
                              float nx, float ny, float nz) {
        void emit(VertexConsumer out) { out.addVertex(x, y, z, color, u, v, overlay, light, nx, ny, nz); }
    }

    static void item(VertexConsumer out, PoseStack pose, Item item) {
        item(out, pose, item, ItemDisplayContext.GUI);
    }

    private static void item(VertexConsumer out, PoseStack pose, Item item, ItemDisplayContext context) {
        if (item == Items.AIR) return;
        var vertices = new ArrayList<IconVertex>();
        TextureAtlasSprite sprite = null;
        try {
            var renderer = Minecraft.getInstance().getItemRenderer();
            var stack = new ItemStack(item);
            var model = renderer.getItemModelShaper().getItemModel(stack);
            // Model transforms receive a private stack, even when a mod forgets to pop or throws.
            var local = new PoseStack();
            local.mulPose(pose.last().pose());
            var staged = new VertexConsumerWrapper(out) {
                @Override public void addVertex(float x, float y, float z, int color, float u, float v,
                        int overlay, int light, float nx, float ny, float nz) {
                    vertices.add(new IconVertex(x, y, z, color, u, v, overlay, light, nx, ny, nz));
                }
            };
            // A single atlas VBO cannot host custom renderers or a second (glint) pass. Exact type:
            // a subclass, override or special in-hand model could swap in a BEWLR after this check.
            if (context == ItemDisplayContext.FIXED && model != null && model.getClass() == SimpleBakedModel.class
                    && model.getOverrides() == ItemOverrides.EMPTY && item != Items.TRIDENT && item != Items.SPYGLASS
                    && !stack.hasFoil()) {
                ValueBoxRenderer.renderItemIntoValueBox(stack, local, type -> staged, LIGHT, OVERLAY);
            } else {
                if (model != null && !model.isCustomRenderer()) model = model.applyTransform(context, local, false);
                if (model != null && !model.isCustomRenderer()) {
                    local.translate(-.5f, -.5f, -.5f);
                    renderer.renderModelLists(model, stack, LIGHT, OVERLAY, local, staged);
                }
            }
            if (vertices.isEmpty() && model != null) sprite = model.getParticleIcon(ModelData.EMPTY);
        } catch (RuntimeException | LinkageError unsupported) {
            vertices.clear();
        }
        if (!vertices.isEmpty() && vertices.size() % 4 == 0) {
            for (var vertex : vertices) vertex.emit(out);
            return;
        }
        float u0, u1, v0, v1;
        try {
            if (sprite == null) sprite = Minecraft.getInstance().getModelManager().getMissingModel().getParticleIcon(ModelData.EMPTY);
            u0 = sprite.getU0(); u1 = sprite.getU1(); v0 = sprite.getV0(); v1 = sprite.getV1();
        } catch (RuntimeException | LinkageError unavailable) {
            return; // The row name and counts remain usable even if no atlas is available.
        }
        for (int i = 0; i < 4; i++) {
            boolean left = i == 0 || i == 1, top = i == 0 || i == 3;
            out.addVertex(pose.last(), left ? -.5f : .5f, top ? .5f : -.5f, 0).setColor(-1)
                    .setUv(left ? u0 : u1, top ? v0 : v1)
                    .setOverlay(OVERLAY).setLight(LIGHT).setNormal(pose.last(), 0, 0, 1);
        }
    }

    /** Only one unfinished batch owns native memory. VBOs stay drawable until a complete replacement
     * is available. A changed layer cancels its batch, never one from an unrelated section. */
    private final class Bake {
        final Layer layer;
        final PoseStack pose = new PoseStack();
        final Set<BlockPos> baked = new HashSet<>();
        final Iterator<Cell> radios;
        final Iterator<Slot> slots;
        final SectionCells.Terrain terrain;
        final PreviewSections.Neighbors neighbors;
        int cursor;
        final ByteBufferBuilder memory;
        final BufferBuilder builder;

        Bake(Layer layer) {
            this.layer = layer;
            if (layer.pass() == Pass.DEVICES) {
                var group = devices.get(layer.base());
                radios = group.radios.iterator();
                slots = group.slots.iterator();
                terrain = null;
                neighbors = null;
            } else {
                terrain = cells.terrain().get(layer.base());
                radios = java.util.Collections.emptyIterator();
                slots = java.util.Collections.emptyIterator();
                neighbors = new PreviewSections.Neighbors(cells, layer.base());
            }
            memory = new ByteBufferBuilder(32 * 1024);
            try {
                builder = new BufferBuilder(memory, VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_TEX_COLOR);
            } catch (RuntimeException | Error failure) {
                memory.close();
                throw failure;
            }
        }

        boolean advance(long deadline) {
            // Do not materialize a Cell or BlockPos for buried blocks, empty space or the other pass.
            while (terrain != null && cursor < terrain.size()) {
                int i = terrain.occupiedIndex(cursor++);
                var state = terrain.state(i);
                if (!terrain.mixed() || SectionCells.signal(state) == (layer.pass() == Pass.SIGNAL)) {
                    int exposed = neighbors.exposed(i);
                    if (exposed != 0) {
                        var cell = new Cell(SectionCells.local(layer.base(), i), state);
                        bakeCell(builder, pose, layer.base(), cell, exposed);
                        if (System.nanoTime() - deadline >= 0) return false;
                    }
                }
                if ((cursor & 31) == 0 && System.nanoTime() - deadline >= 0) return false;
            }
            while (radios.hasNext()) {
                bakeCell(builder, pose, layer.base(), radios.next(), -1);
                if (System.nanoTime() - deadline >= 0) return false;
            }
            while (slots.hasNext()) {
                bakeSlot(builder, pose, layer.base(), baked, slots.next());
                if (System.nanoTime() - deadline >= 0) return false;
            }
            return true;
        }

        void upload() {
            var data = builder.build();
            VertexBuffer previous = buffers.remove(layer);
            if (data == null) {
                if (previous != null) previous.close();
                return;
            }
            VertexBuffer vbo = previous != null ? previous : new VertexBuffer(VertexBuffer.Usage.STATIC);
            try {
                vbo.bind();
                vbo.upload(data); // upload consumes and closes the mesh
                buffers.put(layer, vbo);
            } catch (RuntimeException | Error error) {
                vbo.close();
                throw error;
            } finally {
                VertexBuffer.unbind();
            }
        }
    }

    private void drawDisplays(GuiGraphics g, Matrix4f camera, int left, int top, int right, int bottom) {
        if (displays.isEmpty()) return;
        var view = new Matrix4f(g.pose().last().pose()).mul(camera);
        var at = new Vector3f();
        float rx = Math.abs(camera.m00()) + Math.abs(camera.m10()) + Math.abs(camera.m20());
        float ry = Math.abs(camera.m01()) + Math.abs(camera.m11()) + Math.abs(camera.m21());
        try {
            for (var entry : displays.entrySet()) {
                if (!buffers.containsKey(entry.getKey())) continue;
                var base = entry.getKey().base();
                camera.transformPosition(base.getX() - origin.getX() + 8, base.getY() - origin.getY() + 8,
                        base.getZ() - origin.getZ() + 8, at);
                if (at.x + 9*rx < left || at.x - 9*rx > right || at.y + 9*ry < top || at.y - 9*ry > bottom) continue;
                for (var gauge : entry.getValue()) {
                    if (!fallbackBodies.isEmpty() && fallbackBodies.contains(mirror.getBlockState(gauge.key().pos()))) continue;
                    camera.transformPosition(faces.get(gauge.key()).center(), at);
                    if (at.x + rx < left || at.x - rx > right || at.y + ry < top || at.y - ry > bottom) continue;
                    NativePanelRender.draw(mirror, gauge.key(), gauge.device(), origin, view, g.bufferSource(), LIGHT, OVERLAY);
                }
            }
        } finally { g.bufferSource().endBatch(); }
    }

    /** Called under the canvas scissor. Keep the rest of the container's depth buffer intact. */
    void draw(GuiGraphics g, Matrix4f camera, int left, int top, int right, int bottom) {
        g.flush();
        int previous = RenderSystem.getShaderTexture(0);
        var modelView = new Matrix4f(RenderSystem.getModelViewMatrix()).mul(g.pose().last().pose()).mul(camera);
        RenderSystem.enableDepthTest();
        RenderSystem.depthMask(true);
        RenderSystem.clear(GL11.GL_DEPTH_BUFFER_BIT, Minecraft.ON_OSX);
        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        RenderSystem.setShaderTexture(0, InventoryMenu.BLOCK_ATLAS);
        try {
            var local = new Matrix4f();
            var center = new Vector3f();
            // Orthographic projection of each section's bounding box, plus a block of model overhang.
            float rx = 9 * (Math.abs(camera.m00()) + Math.abs(camera.m10()) + Math.abs(camera.m20()));
            float ry = 9 * (Math.abs(camera.m01()) + Math.abs(camera.m11()) + Math.abs(camera.m21()));
            for (var entry : buffers.entrySet()) {
                BlockPos base = entry.getKey().base();
                int x = base.getX() - origin.getX(), y = base.getY() - origin.getY(), z = base.getZ() - origin.getZ();
                camera.transformPosition(x + 8, y + 8, z + 8, center);
                if (center.x + rx < left || center.y + ry < top || center.x - rx > right || center.y - ry > bottom) continue;
                // A new minimum while streaming changes the camera origin, not any baked vertices.
                draw(entry.getValue(), local.set(modelView).translate(x, y, z));
            }
            VertexBuffer.unbind();
            drawDisplays(g, camera, left, top, right, bottom);
            drawCounts(g, camera, left, top, right, bottom);
        } finally {
            VertexBuffer.unbind();
            RenderSystem.setShaderTexture(0, previous);
            RenderSystem.disableBlend();
            RenderSystem.clear(GL11.GL_DEPTH_BUFFER_BIT, Minecraft.ON_OSX);
        }
    }

    private static void draw(VertexBuffer vbo, Matrix4f modelView) {
        if (vbo == null) return;
        vbo.bind();
        vbo.drawWithShader(modelView, RenderSystem.getProjectionMatrix(), GameRenderer.getPositionTexColorShader());
    }

    @Override public void close() {
        try (var level = mirror) {
            try {
                cancel();
            } finally {
                for (var buffer : buffers.values()) {
                    try { buffer.close(); }
                    catch (RuntimeException failure) { LogUtils.getLogger().warn("Could not release preview VBO", failure); }
                }
            }
        } finally {
            mirror = null;
            pending.clear();
            buffers.clear();
            devices = Map.of();
            cells = null;
            snapshot = null;
            atlasGeneration = null;
            fallbackBodies.clear();
            origin = BlockPos.ZERO;
            cx = cy = cz = 0;
            radius = 1;
            faces.clear();
            counts.clear();
            displays.clear();
            poweredLinks.clear();
            broken.clear();
        }
    }
}
