package dev.factorycontroller;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Set;

import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import com.mojang.blaze3d.vertex.PoseStack;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock.PanelSlot;
import com.simibubi.create.content.redstone.link.RedstoneLinkBlock;
import dev.factorycontroller.FactorySnapshot.Cell;
import dev.factorycontroller.PreviewSections.Layer;
import dev.factorycontroller.PreviewSections.Pass;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.RegistryAccess;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.AttachFace;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.phys.Vec3;

/** Exercise the render-side data path without Minecraft, a window, or OpenGL. */
final class PreviewSectionsCheck {
    private static void boardHits(BlockState gauge) {
        var pos = new BlockPos(-29_990_000, -31, -4097);
        for (var mount : AttachFace.values()) for (var side : Direction.Plane.HORIZONTAL) {
            var state = gauge.setValue(FactoryPanelBlock.FACE, mount).setValue(FactoryPanelBlock.FACING, side);
            var cell = new Cell(pos, state);
            // No gauge records: even an unoccupied quadrant needs an accurate native hit.
            for (var slot : PanelSlot.values()) {
                var pose = new PoseStack();
                PreviewMesh.orientSlot(pose, state, slot);
                var local = pose.last().pose().transformPosition(0, 0, 1.5f / 16, new Vector3f());
                var target = Vec3.atLowerCornerOf(pos).add(local.x, local.y, local.z);
                // Oblique enough that a cube-entry hit would select the opposite column.
                var towardEye = pose.last().pose().transformDirection(slot.xOffset == 0 ? -.5f : .5f, 0, 1, new Vector3f());
                var rotation = new Quaternionf().rotationTo(towardEye.normalize(), new Vector3f(0, 0, 1));
                var camera = new Matrix4f().translation(108, 92, 0).scale(48, -48, 32).rotate(rotation)
                        .translate(-local.x, -local.y, -local.z);
                var hit = PreviewMesh.pick(List.of(cell), pos, camera, 108, 92);
                assert hit != null && hit.cell() == cell && hit.location().distanceTo(target) < 1e-5 : hit;
                assert FactoryPanelBlock.getTargetedSlot(pos, state, hit.location()) == slot : hit;
            }
        }
        // A ray passing over a floor panel should continue to the next cell, not hit an invisible cube.
        var floor = new Cell(pos, gauge.setValue(FactoryPanelBlock.FACE, AttachFace.FLOOR));
        var stone = new Cell(pos.north(), Blocks.STONE.defaultBlockState());
        var sideView = new Matrix4f().translation(-.5f, -.5f, 0);
        var hit = PreviewMesh.pick(List.of(floor, stone), pos, sideView, 0, 0);
        assert hit != null && hit.cell() == stone && hit.face() == Direction.SOUTH;
        assert hit.location().equals(Vec3.atLowerCornerOf(pos).add(.5, .5, 0));
    }

    static void run(RegistryAccess registries, BlockState gauge, BlockState radio) {
        boardHits(gauge);
        var stone = Blocks.STONE.defaultBlockState();
        var lamp = Blocks.REDSTONE_LAMP.defaultBlockState();
        var p = new BlockPos(-1, 10, 5);
        var base = SectionCells.origin(p);
        assert base.equals(new BlockPos(-16, 0, 0));
        var a = new Cell(p, lamp);
        var b = new Cell(p.east(), stone);
        var inside = new Cell(p.west(), stone);
        var first = SectionCells.of(List.of(a, b, inside));
        var mixed = first.terrain().get(base);
        assert mixed.mixed() && mixed.size() == 2;
        assert mixed.occupiedIndex(0) == SectionCells.index(p.west()) && mixed.occupiedIndex(1) == SectionCells.index(p);
        var lampOnly = SectionCells.of(List.of(a));
        assert PreviewSections.changes(null, lampOnly).equals(Set.of(new Layer(base, Pass.SIGNAL)));
        assert !lampOnly.terrain().get(base).mixed();
        var lit = SectionCells.of(List.of(new Cell(p, lamp.cycle(BlockStateProperties.LIT)), b, inside));
        assert PreviewSections.changes(first, lit).equals(Set.of(new Layer(base, Pass.SIGNAL)));
        var opened = SectionCells.of(List.of(b, inside));
        var changed = PreviewSections.changes(lit, opened);
        assert changed.contains(new Layer(base, Pass.SIGNAL));
        assert !new Layer(base, Pass.SIGNAL).presentIn(opened) && new Layer(base, Pass.TERRAIN).presentIn(opened);
        assert PreviewSections.changes(opened, lit).contains(new Layer(base, Pass.SIGNAL));
        assert changed.contains(new Layer(base, Pass.TERRAIN));
        assert changed.contains(new Layer(BlockPos.ZERO, Pass.TERRAIN));
        assert !changed.contains(new Layer(BlockPos.ZERO, Pass.SIGNAL));
        var cut = SectionCells.of(List.of(b));
        assert PreviewSections.changes(first, cut).contains(new Layer(BlockPos.ZERO, Pass.TERRAIN));
        assert PreviewSections.changes(cut, first).contains(new Layer(BlockPos.ZERO, Pass.TERRAIN));

        var devices = new SectionCells(first.terrain(), List.of(new Cell(p.above(), gauge), new Cell(p.below(), radio)), first);
        var on = new SectionCells(first.terrain(), List.of(new Cell(p.above(), gauge),
                new Cell(p.below(), radio.cycle(RedstoneLinkBlock.POWERED))), devices);
        assert PreviewSections.changes(first, devices).isEmpty() && PreviewSections.changes(devices, on).isEmpty();
        try (var level = new ClientFactoryLevel(new TestHost(true))) {
            var map = level.getBlockMap();
            level.update(new FactorySnapshot(1, false, devices, List.of(), List.of()), registries);
            assert map.size() == 5 && map.get(p) == lamp && level.isLoaded(p);
            assert level.getAllPositions().equals(Set.of(p, p.east(), p.west(), p.above(), p.below()));
            assert level.getBlockEntity(p.above()) != null && level.getBlockEntity(p.below()) == null;
            level.update(new FactorySnapshot(2, false, cut, List.of(), List.of()), registries);
            assert map.size() == 1 && !map.containsKey(p) && map.get(p.east()) == stone;
            assert level.getBlockEntity(p.above()) == null;
        }

        // Check wraparound in every orientation, including the -1 / 0 seam on each axis.
        for (Direction side : Direction.values()) {
            var edge = new BlockPos(Math.min(0, -side.getStepX()), Math.min(0, -side.getStepY()), Math.min(0, -side.getStepZ()));
            var shell = new ArrayList<Cell>();
            shell.add(new Cell(edge, stone));
            for (Direction face : Direction.values()) if (face != side) shell.add(new Cell(edge.relative(face), stone));
            var mask = new PreviewSections.Neighbors(SectionCells.of(shell), SectionCells.origin(edge));
            assert mask.exposed(SectionCells.index(edge)) == (1 << side.ordinal()) : side;
            shell.add(new Cell(edge.relative(side), stone));
            assert new PreviewSections.Neighbors(SectionCells.of(shell), SectionCells.origin(edge))
                    .exposed(SectionCells.index(edge)) == 0;
        }
        var origin = new BlockPos(29_990_000, 120, -29_990_000);
        var front = new Cell(origin.offset(1, 0, 2), stone);
        var oblique = new Matrix4f().translation(123, 107, 0).scale(30, -30, 16)
                .rotateY((float) -Math.atan(.5)).translate(-.5f, -.5f, -.5f);
        var hit = PreviewMesh.pick(List.of(new Cell(origin, stone), front), origin, oblique, 123, 107);
        assert hit != null && hit.cell() == front && hit.face() == Direction.SOUTH;
        assert hit.location().distanceTo(Vec3.atLowerCornerOf(origin).add(1.75, .5, 3)) < 1e-5;
        assert PreviewMesh.pick(List.of(front), origin, oblique, 123, 140) == null;

        // The initial bake plan and a status-only frame need section references, not 2M cells.
        var dense = new HashMap<BlockPos, SectionCells.Terrain>();
        for (int x = -64; x < 64; x += 16) for (int y = 0; y < 128; y += 16) for (int z = -64; z < 64; z += 16) {
            var corner = new BlockPos(x, y, z);
            var states = new BlockState[4096];
            Arrays.fill(states, stone);
            dense.put(corner, new SectionCells.Terrain(corner, states));
        }
        var full = new SectionCells(dense, List.of(), null);
        var initial = PreviewSections.changes(null, full);
        assert full.size() == 128 * 128 * 128 && initial.size() == dense.size();
        assert initial.stream().allMatch(layer -> layer.pass() == Pass.TERRAIN && layer.presentIn(full));
        assert PreviewSections.changes(full, new SectionCells(dense, List.of(), full)).isEmpty();
        var camera = new Matrix4f().translation(100, 100, 0).scale(.4f, -.4f, .4f).translate(-64.5f, -64.5f, -64.5f);
        var picked = PreviewMesh.pick(full, new BlockPos(-64, 0, -64), camera, 100, 100);
        assert picked != null && picked.face() == Direction.SOUTH && picked.cell().pos().equals(new BlockPos(0, 64, 63));
        System.out.println("PASS: 128^3 preview planning, section boundary culling, lamp/device deltas, mirror and DDA picking");
    }
}
