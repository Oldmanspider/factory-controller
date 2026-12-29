package dev.factorycontroller;

import java.util.LinkedHashSet;
import java.util.Set;

import org.joml.Matrix4f;
import org.joml.Vector3f;

import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock;
import dev.factorycontroller.FactorySnapshot.Cell;
import dev.factorycontroller.SectionCells.Terrain;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/** CPU-only section invalidation and picking. Positions here are always absolute (including negatives). */
final class PreviewSections {
    enum Pass { TERRAIN, SIGNAL, DEVICES }
    record Layer(BlockPos base, Pass pass) {
        boolean presentIn(SectionCells cells) {
            var region = cells.terrain().get(base);
            return region != null && region.hasLayer(pass == Pass.SIGNAL);
        }
    }
    private static final Direction[] SIDES = Direction.values();

    // Only cull directional quads against opaque full blocks. Thin boards and links never hide
    // a neighbour: they are deliberately absent from the terrain arrays.
    private static boolean occludes(BlockState state) {
        if (state == null) return false;
        try {
            return state.getRenderShape() == RenderShape.MODEL && state.isSolidRender(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
        } catch (RuntimeException | LinkageError unsupported) {
            return false;
        }
    }

    /** Lookup the six touching sections once per batch, not six Cell allocations per block. */
    static final class Neighbors {
        private final Terrain center;
        private final Terrain[] adjacent = new Terrain[SIDES.length];

        Neighbors(SectionCells cells, BlockPos base) {
            center = cells.terrain().get(base);
            for (Direction side : SIDES) adjacent[side.ordinal()] = cells.terrain().get(base.relative(side, 16));
        }

        int exposed(int index) {
            int visible = 0;
            for (Direction side : SIDES) {
                int x = (index & 15) + side.getStepX();
                int y = (index >> 8) + side.getStepY();
                int z = (index >> 4 & 15) + side.getStepZ();
                Terrain section = ((x | y | z) & ~15) == 0 ? center : adjacent[side.ordinal()];
                int i = (x & 15) | (z & 15) << 4 | (y & 15) << 8;
                if (section == null || !occludes(section.state(i))) visible |= 1 << side.ordinal();
            }
            return visible;
        }
    }

    static Set<Layer> changes(SectionCells old, SectionCells next) {
        Set<Layer> dirty = new LinkedHashSet<>();
        if (old == next) return dirty;
        if (old == null) {
            next.terrain().forEach((base, region) -> {
                if (region.hasLayer(false)) dirty.add(new Layer(base, Pass.TERRAIN));
                if (region.hasLayer(true)) dirty.add(new Layer(base, Pass.SIGNAL));
            });
            return dirty;
        }
        // Incremental edits need exact boundary/occluder comparisons. Bound that synchronous
        // work even for wholesale replacements; new streaming sections don't require expansion.
        int remaining = 2;
        for (BlockPos base : old.terrain().keySet()) {
            Terrain before = old.terrain().get(base), after = next.terrain().get(base);
            if (before == after) continue;
            if (after == null || remaining-- <= 0) {
                adjacent(dirty, base, next);
                continue;
            }
            for (int i = 0; i < SectionCells.VOLUME; i++) {
                BlockState a = before.state(i), b = after.state(i);
                if (a == b) continue;
                if (a != null) dirty.add(layer(base, a));
                if (b != null) dirty.add(layer(base, b));
                if (occludes(a) == occludes(b)) continue;
                both(dirty, base);
                BlockPos pos = SectionCells.local(base, i);
                for (Direction side : SIDES) {
                    BlockPos neighbor = pos.relative(side), other = SectionCells.origin(neighbor);
                    if (other.equals(base)) continue;
                    Terrain region = next.terrain().get(other);
                    if (region == null) continue;
                    BlockState state = region.state(SectionCells.index(neighbor));
                    if (state != null) dirty.add(layer(other, state));
                }
            }
        }
        for (BlockPos base : next.terrain().keySet()) {
            if (old.terrain().containsKey(base)) continue;
            both(dirty, base);
            for (Direction side : SIDES) {
                BlockPos neighbor = base.relative(side, 16);
                if (old.terrain().containsKey(neighbor) && next.terrain().containsKey(neighbor)) both(dirty, neighbor);
            }
        }
        // A pass losing its last block must invalidate its old VBO even if the other pass remains.
        dirty.removeIf(layer -> !layer.presentIn(next) && !layer.presentIn(old));
        return dirty;
    }

    private static Layer layer(BlockPos base, BlockState state) {
        return new Layer(base, SectionCells.signal(state) ? Pass.SIGNAL : Pass.TERRAIN);
    }

    private static void adjacent(Set<Layer> dirty, BlockPos base, SectionCells next) {
        both(dirty, base);
        for (Direction side : SIDES) {
            BlockPos neighbor = base.relative(side, 16);
            if (next.terrain().containsKey(neighbor)) both(dirty, neighbor);
        }
    }

    private static void both(Set<Layer> dirty, BlockPos base) {
        dirty.add(new Layer(base, Pass.TERRAIN));
        dirty.add(new Layer(base, Pass.SIGNAL));
    }

    /** Clip first, then visit voxels front-to-back. Use the mouse plane, not the near plane,
     * as the floating point origin to avoid cancellation at small zoom and near a world border. */
    static PreviewMesh.Hit pick(SectionCells cells, BlockPos origin, Matrix4f camera, int mx, int my) {
        if (cells == null || cells.isEmpty()) return null;
        var inverse = new Matrix4f(camera).invertAffine();
        var start = inverse.transformPosition(mx, my, 0, new Vector3f());
        var ray = inverse.transformDirection(0, 0, -1, new Vector3f());
        if (!start.isFinite() || !ray.isFinite() || ray.lengthSquared() == 0) return null;
        return new Trace(cells, start, ray, origin).visit();
    }

    private static final class Trace {
        private final SectionCells cells;
        private final BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        private final double x, y, z, dx, dy, dz;

        Trace(SectionCells cells, Vector3f start, Vector3f ray, BlockPos origin) {
            this.cells = cells;
            x = (double) start.x + origin.getX();
            y = (double) start.y + origin.getY();
            z = (double) start.z + origin.getZ();
            dx = ray.x; dy = ray.y; dz = ray.z;
        }

        private static double entry(double p, double d, int lo, int hi) {
            if (d == 0) return p < lo || p >= hi ? Double.POSITIVE_INFINITY : Double.NEGATIVE_INFINITY;
            return ((d > 0 ? lo : hi) - p) / d;
        }

        private static double step(double p, double d, int i) {
            return d == 0 ? Double.POSITIVE_INFINITY : ((d > 0 ? i + 1 : i) - p) / d;
        }

        private static int initial(double p, double d, double t, int lo, int hi) {
            double at = p + d * t;
            int i = d < 0 ? (int) Math.ceil(at) - 1 : (int) Math.floor(at);
            return Math.clamp(i, lo, hi - 1);
        }

        // The four native slot centers lie 1.5 pixels off the mounting surface. Intersect
        // the whole board (including vacant slots), not the near side of its unit cube.
        private double boardPlane(BlockState state) {
            var normal = FactoryPanelBlock.connectedDirection(state);
            var axis = normal.getAxis();
            double d = axis.choose(dx, dy, dz);
            if (d == 0) return Double.POSITIVE_INFINITY;
            double depth = normal.getAxisDirection() == Direction.AxisDirection.POSITIVE ? 1.5 / 16 : 1 - 1.5 / 16;
            return (cursor.get(axis) + depth - axis.choose(x, y, z)) / d;
        }

        PreviewMesh.Hit visit() {
            var box = cells.bounds();
            int x0 = box.minX(), y0 = box.minY(), z0 = box.minZ();
            int x1 = box.maxX() + 1, y1 = box.maxY() + 1, z1 = box.maxZ() + 1;
            double tx = entry(x, dx, x0, x1), ty = entry(y, dy, y0, y1), tz = entry(z, dz, z0, z1);
            double t = Math.max(tx, Math.max(ty, tz));
            double exit = -Math.max(entry(x, -dx, x0, x1), Math.max(entry(y, -dy, y0, y1), entry(z, -dz, z0, z1)));
            if (t >= exit || exit < -480) return null;
            Direction fx = dx > 0 ? Direction.WEST : Direction.EAST;
            Direction fy = dy > 0 ? Direction.DOWN : Direction.UP;
            Direction fz = dz > 0 ? Direction.NORTH : Direction.SOUTH;
            Direction face = t == tx ? fx : t == ty ? fy : fz;
            int i = initial(x, dx, t, x0, x1), j = initial(y, dy, t, y0, y1), k = initial(z, dz, t, z0, z1);
            while (t < exit) {
                Cell cell = cells.at(cursor.set(i, j, k));
                tx = step(x, dx, i); ty = step(y, dy, j); tz = step(z, dz, k);
                double next = Math.min(tx, Math.min(ty, tz));
                if (cell != null) {
                    double at = cell.state().getBlock() instanceof FactoryPanelBlock || Templates.block(cell.state()) ? boardPlane(cell.state()) : t;
                    if (at >= t && at < next)
                        return new PreviewMesh.Hit(cell, face, new Vec3(x + dx * at, y + dy * at, z + dz * at));
                }
                t = next;
                // Step all tied axes: a voxel touched only at an edge isn't in the ray's path.
                if (tx == t) { i += dx > 0 ? 1 : -1; face = fx; }
                if (ty == t) { j += dy > 0 ? 1 : -1; face = fy; }
                if (tz == t) { k += dz > 0 ? 1 : -1; face = fz; }
            }
            return null;
        }
    }
}
