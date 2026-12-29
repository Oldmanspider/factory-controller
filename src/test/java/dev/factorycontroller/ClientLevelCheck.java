package dev.factorycontroller;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.joml.Matrix4f;
import org.joml.Vector3f;

import com.mojang.blaze3d.vertex.PoseStack;
import com.simibubi.create.Create;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBehaviour;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock.PanelSlot;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock.PanelState;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock.PanelType;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelModel;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition;
import com.simibubi.create.foundation.blockEntity.behaviour.BehaviourType;
import com.simibubi.create.foundation.blockEntity.behaviour.BlockEntityBehaviour;
import dev.engine_room.flywheel.impl.extension.PoseStackExtension;
import dev.engine_room.flywheel.lib.transform.PoseTransformStack;
import dev.factorycontroller.FactorySnapshot.Cell;
import dev.factorycontroller.FactorySnapshot.Gauge;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.resources.model.SimpleBakedModel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.RegistryAccess;
import net.minecraft.util.RandomSource;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.AttachFace;
import net.neoforged.neoforge.client.model.data.ModelData;

/** Real client-side Catnip/BE/model data on a host that throws on any block or chunk access. */
final class ClientLevelCheck {
    // The standalone JVM has no Flywheel PoseStackMixin. Supply only its adapter, not a mock rotation.
    private static final class TestPose extends PoseStack implements PoseStackExtension {
        private final PoseTransformStack transform = new PoseTransformStack(this);
        @Override public PoseTransformStack flywheel$transformStack() { return transform; }
    }

    // Exercise Create's own gatherModelData and slot selection; only intercept the final atlas lookup.
    private static final class ModelProbe extends FactoryPanelModel {
        final Map<PanelSlot, PanelState> emitted = new EnumMap<>(PanelSlot.class);

        ModelProbe() {
            super(new SimpleBakedModel(List.of(), Map.of(), false, false, false, null, null, null));
        }

        @Override public void addPanel(List<BakedQuad> quads, BlockState state, PanelSlot slot, PanelType type,
                PanelState mode, RandomSource random, ModelData data, RenderType layer, boolean ponder) {
            assert !ponder && type == PanelType.NETWORK;
            assert emitted.put(slot, mode) == null : "Duplicate panel";
        }

        Map<PanelSlot, PanelState> sample(ClientFactoryLevel mirror, BlockPos pos) {
            emitted.clear();
            var state = mirror.getBlockState(pos);
            var data = getModelData(mirror, pos, state, ModelData.EMPTY);
            getQuads(state, null, RandomSource.create(0), data, null);
            return emitted;
        }
    }

    static void run(RegistryAccess registries, BlockState gauge, BlockState link) {
        picking();
        statuses();
        var host = new TestHost(true);
        failingUnload(host, registries, gauge);
        try {
            new ClientFactoryLevel(new TestHost(false));
            throw new AssertionError("Accepted server host");
        } catch (IllegalArgumentException expected) { }
        var pos = new BlockPos(-8, 19, 12);
        var key = new FactoryPanelPosition(pos, PanelSlot.TOP_RIGHT);
        var sibling = new FactoryPanelPosition(pos, PanelSlot.BOTTOM_LEFT);
        var server = new FactoryWorld(new TestHost(false), UUID.randomUUID());
        var model = new ModelProbe();
        var mirror = new ClientFactoryLevel(host);
        try (mirror; var other = new ClientFactoryLevel(host)) {
            assert server.setBlock(pos, gauge) && server.enablePanel(key) && server.enablePanel(sibling);
            var source = server.panelAt(key);
            assert source.setFilter(new ItemStack(Items.IRON_INGOT));
            source.count = 7;
            source.upTo = true;
            server.panelAt(sibling).count = 0;
            var full = FactorySnapshot.capture(server, true);
            var cells = List.of(new Cell(pos, gauge), new Cell(pos.east(), link),
                    new Cell(pos.above(), Blocks.BARREL.defaultBlockState()));
            var view = new FactorySnapshot(37, true, cells, full.gauges(), List.of());
            int powerVersion = Create.REDSTONE_LINK_NETWORK_HANDLER.globalPowerVersion.get();
            mirror.update(view, registries);
            other.update(view, registries);
            assert mirror.isClientSide() && mirror.belongsTo(host) && !mirror.belongsTo(new TestHost(true));
            assert mirror.getGameTime() == 37 && mirror.getBlockState(pos.below()).isAir();
            assert mirror.getBlockState(pos.east()) == link && mirror.getBlockEntity(pos.east()) == null;
            assert mirror.getBlockState(pos.above()).is(Blocks.BARREL) && mirror.getBlockEntity(pos.above()) == null;
            assert mirror.getLightEngine() == mirror.getChunkSource().getLightEngine();
            assert !mirror.setBlock(pos, link, 3) && !mirror.setBlock(pos, link, 3, 16);
            assert !mirror.removeBlock(pos, false) && !mirror.addFreshEntity(null);
            var board = (FactoryWorldCheck.TestBoard) mirror.getBlockEntity(pos);
            var copy = FactoryPanelBehaviour.at(mirror, key);
            assert board.getLevel() == mirror && !board.isVirtual() && board.activePanels() == 2;
            assert copy != source && copy != FactoryPanelBehaviour.at(other, key);
            assert copy.getClass() == FactoryPanelBehaviour.class && copy.getFilter().is(Items.IRON_INGOT);
            assert copy.count == 7 && copy.upTo && copy.targetedBy.isEmpty();
            assert copy.getWorld() == mirror && copy.isActive();
            var label = PreviewMesh.countLabel(copy);
            assert label != null && label.getString().contains("7") : label;
            assert PreviewMesh.countLabel(source) == null && PreviewMesh.countLabel(mirror.behaviour(sibling)) == null;
            System.out.println("PASS: Create native count label on filtered mirror only, never on server or blank slot");
            var slider = copy.createBoard(null, null);
            assert slider.rows().size() == 2 && slider.maxValue() == 100 && slider.milestoneInterval() == 10;
            assert copy.getValueSettings().row() == 0 && copy.getValueSettings().value() == 7;
            assert GaugeAction.pack(copy.getValueSettings()) == 7;
            assert model.sample(mirror, pos).equals(Map.of(key.slot(), PanelState.ACTIVE, sibling.slot(), PanelState.PASSIVE));
            var display = view.gauges().stream().filter(g -> g.key().equals(key)).findFirst().orElseThrow();
            assert mirror.skin(display).nativeSlot() && mirror.skin(display).bulb();
            var detached = VirtualPanelScreen.display(copy, display, "装配线 A");
            assert detached.recipeAddress.equals("装配线 A") && copy.recipeAddress.isEmpty();
            assert detached != copy && detached.getWorld() == mirror && detached.getFrogAddress() == null;
            var input = new com.simibubi.create.content.logistics.factoryBoard.FactoryPanelConnection(key, 3);
            var stack = VirtualPanelScreen.input(detached, input);
            assert stack.count == 3 && stack.stack.is(Items.IRON_INGOT) && copy.targetedBy.isEmpty();
            assert com.simibubi.create.content.logistics.factoryBoard.FactoryPanelScreen.class
                    .isAssignableFrom(VirtualPanelScreen.class);
            System.out.println("PASS: native FactoryPanelScreen subclass resolves input stacks in the detached client mirror");
            copy.count = 0; // Prove both the cache key and Create model consume the mirror, not just the packet.
            mirror.update(view, registries);
            assert !mirror.skin(display).bulb() && model.sample(mirror, pos).get(key.slot()) == PanelState.PASSIVE;
            assert source.count == 7 && FactoryPanelBehaviour.at(other, key).count == 7;

            var powered = gauge.cycle(FactoryPanelBlock.POWERED);
            var changed = new FactorySnapshot(38, true, List.of(new Cell(pos, powered)), List.of(display), List.of());
            mirror.update(changed, registries);
            assert board == mirror.getBlockEntity(pos) && board.getBlockState() == powered && copy.count == 7;
            assert mirror.getBlockState(pos.east()).isAir() && FactoryPanelBehaviour.at(mirror, sibling) == null;
            assert model.sample(mirror, pos).equals(Map.of(key.slot(), PanelState.ACTIVE));
            for (var mount : AttachFace.values()) for (var facing : Direction.Plane.HORIZONTAL) {
                var state = gauge.setValue(FactoryPanelBlock.FACE, mount).setValue(FactoryPanelBlock.FACING, facing);
                for (var slot : PanelSlot.values()) {
                    var pose = new PoseStack();
                    PreviewMesh.orientSlot(pose, state, slot);
                    var center = pose.last().pose().transformPosition(0, 0, 1.5f / 16, new Vector3f());
                    var nativeCenter = board.panels.get(slot).getSlotPositioning().getLocalOffset(mirror, pos, state);
                    assert center.distance(nativeCenter.toVector3f()) < .001f : mount + " " + facing + " " + slot;
                    var nativePose = new TestPose();
                    var preview = new TestPose();
                    var fallback = new PoseStack();
                    var target = new FactoryPanelPosition(pos, slot);
                    board.panels.get(slot).getSlotPositioning().transform(mirror, pos, state, nativePose);
                    PreviewMesh.filterPose(preview, mirror, target, state, board.panels.get(slot));
                    PreviewMesh.filterPose(fallback, mirror, target, state, null);
                    assert nativePose.last().pose().equals(preview.last().pose(), 1e-5f);
                    assert nativePose.last().pose().equals(fallback.last().pose(), 1e-5f) : mount + " " + facing + " " + slot;
                }
            }
            System.out.println("PASS: 48 filter poses and missing-mirror markers match native slot matrices");
            mirror.update(new FactorySnapshot(39, false, changed.cells(), List.of(), List.of()), registries);
            assert board.activePanels() == 0 && model.sample(mirror, pos).isEmpty();
            assert board.ticks == 0 && board.initializations == 0 && board.lazy == 0;
            mirror.update(new FactorySnapshot(40, false, List.of(new Cell(pos, link)), List.of(), List.of()), registries);
            assert board.isRemoved() && !board.hasLevel() && mirror.getBlockEntity(pos) == null;
            assert !mirror.getRenderedBlockEntities().iterator().hasNext();
            mirror.update(view, registries);
            var fresh = mirror.getBlockEntity(pos);
            assert fresh != null && fresh != board && model.sample(mirror, pos).size() == 2;
            mirror.update(FactorySnapshot.capture(null, true), registries);
            assert fresh.isRemoved() && !fresh.hasLevel() && mirror.getAllPositions().isEmpty();
            mirror.update(view, registries);
            var last = mirror.getBlockEntity(pos);
            mirror.close();
            assert last.isRemoved() && !last.hasLevel() && !mirror.isLoaded(pos) && !mirror.belongsTo(host);
            assert mirror.getGameTime() == 0 && other.getGameTime() == 37 && other.isLoaded(pos);
            assert Create.REDSTONE_LINK_NETWORK_HANDLER.globalPowerVersion.get() == powerVersion;
            try {
                mirror.update(view, registries);
                throw new AssertionError("Resurrected a closed mirror");
            } catch (IllegalStateException expected) { }
        } finally { server.release(); }
        System.out.println("PASS: client-only Catnip mirrors, native model slot selection, 48 slot transforms, updates and cleanup without ticks/radios");
    }

    private static void failingUnload(TestHost host, RegistryAccess registries, BlockState gauge) {
        var mirror = new ClientFactoryLevel(host);
        var pos = BlockPos.ZERO;
        mirror.update(new FactorySnapshot(1, false, List.of(new Cell(pos, gauge), new Cell(pos.east(), gauge)),
                List.of(), List.of()), registries);
        var first = (FactoryWorldCheck.TestBoard) mirror.getBlockEntities().iterator().next();
        var other = mirror.getBlockEntity(first.getBlockPos().equals(pos) ? pos.east() : pos);
        var failing = new BlockEntityBehaviour(first) {
            final BehaviourType<BlockEntityBehaviour> type = new BehaviourType<>();
            int calls;
            @Override public BehaviourType<?> getType() { return type; }
            @Override public void unload() {
                calls++;
                throw new IllegalStateException("Test add-on refused to unload");
            }
        };
        first.attachBehaviourLate(failing);
        mirror.close();
        mirror.close();
        assert failing.calls == 1 && first.isRemoved() && !first.hasLevel();
        assert other.isRemoved() && !other.hasLevel();
        assert mirror.getAllPositions().isEmpty() && !mirror.getBlockEntities().iterator().hasNext();
        assert !mirror.getRenderedBlockEntities().iterator().hasNext() && !mirror.belongsTo(host);
    }

    private static void picking() {
        var left = new FactoryPreview.Marker(null, 0);
        var right = new FactoryPreview.Marker(null, 1);
        // Oblique view: adjacent projected centers are two pixels apart. Left is closer in Z.
        var camera = new Matrix4f().translation(100, 100, 0).scale(8, -8, 8).rotateY((float) Math.PI / 3);
        left.project(new PreviewMesh.Face(new Vector3f(-.25f, 0, 0), 0, 0, Items.AIR, false), camera);
        right.project(new PreviewMesh.Face(new Vector3f(.25f, 0, 0), 0, 0, Items.AIR, false), camera);
        assert left.at.z > right.at.z && left.hit(101, 100) && right.hit(101, 100);
        assert right.preferredTo(left, 101, 100) && !left.preferredTo(right, 101, 100);
        assert right.preferredTo(left, 101, 102); // Two halos; nearer screen center beats depth.
        assert left.preferredTo(right, 100, 100); // Equal distances break ties by depth.
        assert !left.preferredTo(null, 120, 120);
        left.at.set(101, 100.5f, 10);
        left.up.set(0, .1f, 0);
        assert right.preferredTo(left, 101, 101); // A precise hit must beat even a nearer halo.
    }

    private static Gauge statusSample(boolean satisfied, boolean covered, boolean restocker, boolean missing) {
        return new Gauge(new FactoryPanelPosition(BlockPos.ZERO, PanelSlot.TOP_LEFT), Items.IRON_INGOT,
                satisfied ? 10 : 4, covered ? 6 : 0, 10, satisfied, false, restocker, List.of(),
                10, true, 1, List.of(), List.of(), false, 0, covered, restocker, missing);
    }

    private static void statuses() {
        var covered = statusSample(false, true, false, false);
        var enough = statusSample(true, true, false, false);
        var missing = statusSample(true, true, false, true);
        var restocker = statusSample(true, true, true, true);
        var shortage = statusSample(false, false, false, false);
        assert FactoryPreview.status(covered).equals("promised");
        assert FactoryPreview.status(enough).equals("satisfied");
        assert FactoryPreview.status(missing).equals("missing_address");
        assert FactoryPreview.status(restocker).equals("restocker");
        assert FactoryPreview.status(shortage).equals("short");
        assert List.of(covered, enough, missing, restocker, shortage).stream().map(FactoryPreview::color).distinct().count() == 5;
    }
}
