package dev.factorycontroller;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition;
import com.simibubi.create.content.redstone.link.RedstoneLinkBlock;
import dev.factorycontroller.FactorySnapshot.Cell;
import dev.factorycontroller.FactorySnapshot.Gauge;
import net.minecraft.core.BlockPos;

/** Status changes within one layout revision. Omission means unchanged, never removal. */
final class SnapshotDelta {
    private SnapshotDelta() {}

    private static boolean sameRadio(Cell old, Cell next) {
        return old.state().getBlock() instanceof RedstoneLinkBlock
                && (next.state() == old.state() || next.state() == old.state().cycle(RedstoneLinkBlock.POWERED));
    }

    // The wire representation is a Gauge with all three topology lists empty. Only apply restores them.
    private static Gauge withTopology(Gauge g, Gauge topology) {
        return new Gauge(g.key(), g.item(), g.stock(), g.promised(), g.target(), g.satisfied(), g.powered(),
                g.waiting(), topology == null ? List.of() : topology.inputs(), g.amount(), g.upTo(), g.output(),
                topology == null ? List.of() : topology.inputAmounts(), topology == null ? List.of() : topology.links(),
                g.crafting(), g.unloaded(), g.promisedSatisfied(), g.restocker(), g.missingAddress(), g.expiration(), g.demand(), g.fluid(),
                 topology == null ? List.of() : topology.pattern(), topology == null ? 0 : topology.extraWidth(), g.device());
    }

    private static boolean sameDevice(Gauge old, Gauge next) {
        if (old.device() == null || next.device() == null) return old.device() == next.device();
        if (old.device().projection() != null) return old.device().name().equals(next.device().name())
                && old.device().projection().sameConfiguration(next.device().projection());
        return old.device().status(next.device().output()).equals(next.device());
    }

    private static void compatible(boolean valid) {
        if (!valid) throw new IllegalArgumentException("Factory preview requires a new baseline");
    }

    /** Both arguments are complete device samples, not patches. A status sample may omit the material bill. */
    static FactorySnapshot between(FactorySnapshot before, FactorySnapshot now) {
        compatible(before != null && now != null && now.gameTime() >= before.gameTime());
        var oldCells = new HashMap<BlockPos, Cell>();
        for (var old : before.cells()) if (SectionCells.device(old.state())) compatible(oldCells.put(old.pos(), old) == null);
        var cells = new ArrayList<Cell>();
        for (var cell : now.cells()) {
            if (!SectionCells.device(cell.state())) continue;
            var old = oldCells.remove(cell.pos());
            compatible(old != null);
            if (old.equals(cell)) continue;
            compatible(sameRadio(old, cell));
            cells.add(cell);
        }
        compatible(oldCells.isEmpty());

        var oldGauges = new HashMap<FactoryPanelPosition, Gauge>();
        for (var old : before.gauges()) compatible(oldGauges.put(old.key(), old) == null);
        var gauges = new ArrayList<Gauge>();
        for (var gauge : now.gauges()) {
            var old = oldGauges.remove(gauge.key());
            compatible(old != null);
            if (old.equals(gauge)) continue;
            compatible(sameDevice(old, gauge) && old.inputs().equals(gauge.inputs()) && old.inputAmounts().equals(gauge.inputAmounts())
                    && old.links().equals(gauge.links()) && old.pattern().equals(gauge.pattern()) && old.extraWidth() == gauge.extraWidth());
            gauges.add(withTopology(gauge, null));
        }
        compatible(oldGauges.isEmpty());
        return new FactorySnapshot(now.gameTime(), now.running(), cells, gauges, List.of());
    }

    /** The baseline is a validated full frame or the result of a successful merge. Never mutate it. */
    static FactorySnapshot apply(FactorySnapshot base, FactorySnapshot patch) {
        if (base == null || patch == null || patch.gameTime() < base.gameTime()
                || patch.cells().size() > base.cells().size() || patch.gauges().size() > base.gauges().size()) return null;
        try { SnapshotCodec.validate(patch, false); }
        catch (IllegalArgumentException invalid) { return null; }

        List<Cell> cells = base.cells();
        if (!patch.cells().isEmpty()) {
            var pending = new HashMap<BlockPos, Cell>();
            for (var cell : patch.cells()) pending.put(cell.pos(), cell);
            var updated = new ArrayList<>(cells);
            for (int i = 0; i < cells.size(); i++) {
                var old = cells.get(i);
                var next = pending.remove(old.pos());
                if (next == null) continue;
                if (!sameRadio(old, next)) return null;
                updated.set(i, next);
            }
            if (!pending.isEmpty()) return null;
            cells = updated;
        }

        List<Gauge> gauges = base.gauges();
        if (!patch.gauges().isEmpty()) {
            var pending = new HashMap<FactoryPanelPosition, Gauge>();
            var restockers = new HashMap<BlockPos, Boolean>();
            for (var gauge : patch.gauges()) {
                pending.put(gauge.key(), gauge);
                restockers.put(gauge.key().pos(), gauge.restocker());
            }
            var updated = new ArrayList<>(gauges);
            for (int i = 0; i < gauges.size(); i++) {
                var old = gauges.get(i);
                var next = pending.remove(old.key());
                // Check only invariants that span the patch and baseline. The old graph stays immutable.
                if (next == null) {
                    Boolean restocker = restockers.get(old.key().pos());
                    if (restocker != null && restocker != old.restocker()) return null;
                    continue;
                }
                if (!sameDevice(old, next) || next.crafting() != old.crafting() || next.missingAddress() && !next.restocker() && old.inputs().isEmpty()) return null;
                updated.set(i, withTopology(next, old));
            }
            if (!pending.isEmpty()) return null;
            gauges = updated;
        }
        return new FactorySnapshot(patch.gameTime(), patch.running(), cells, gauges, base.materials());
    }
}
