package dev.factorycontroller;

import java.util.UUID;

import com.simibubi.create.Create;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBehaviour;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlockEntity;
import com.simibubi.create.content.logistics.packagerLink.LogisticallyLinkedBehaviour;
import com.simibubi.create.content.logistics.packagerLink.LogisticsManager;
import com.simibubi.create.content.logistics.packagerLink.PackagerLinkBlock;
import com.simibubi.create.content.logistics.packagerLink.PackagerLinkBlockEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;

/** Layout boundary only. Create owns the behaviours, countdown, recipe, request and promise queue. */
final class FactoryLogistics {
    private FactoryLogistics() {}

    // The menu authorizes the live network. No preview, staged edit or client-supplied stack can clear it.
    static boolean clearPromises(FactoryWorld world, UUID network,
                                 com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition key) {
        if (!world.published() || world.isClosed() || world.running() || !network.equals(world.frequency())) return false;
        var panel = PanelSession.local(world, key);
        if (panel == null || PanelDevices.custom(panel) || panel.getFilter().isEmpty()) return false;
        // Create handles both the UUID-wide queue and a restocker's private queue, including the timer.
        panel.forceClearPromises = true;
        try {
            int remaining = panel.getPromised();
            if (panel.forceClearPromises) return false; // no queue: don't leave a latent clear for a later tick
            FactorySnapshot.promisesCleared(panel, remaining);
            return true;
        } finally { panel.forceClearPromises = false; }
    }

    static int target(FactoryPanelBehaviour panel) {
        if (panel.getFilter().isEmpty()) return 0;
        if (FluidGauges.fluid(panel)) return panel.getAmount();
        int unit = panel.upTo ? 1 : panel.getFilter().getMaxStackSize();
        return Math.clamp((long) panel.getAmount() * unit, 0, Integer.MAX_VALUE);
    }

    static boolean ready(FactoryWorld world, ServerLevel host) {
        if (world.boards().isEmpty()) return false;
        UUID frequency = world.frequency();
        // GlobalLogisticsManager owns, saves and ages this queue. Never tick it once per layout.
        return Create.LOGISTICS.getQueuedPromises(frequency) != null
                && Create.LOGISTICS.getUnloadedLinkCount(frequency) == 0 && loaded(host, frequency, false);
    }

    // FluidLogistics detects arrivals by stock deltas. Paused panels never tick, so a cold
    // receiver may otherwise see its first parcel as initial stock. Prime the normal shared
    // summary once, not a private counter or a second order loop. False = wait for real links.
    static boolean restoreFluidBaseline(LayoutBook book, ServerLevel host) {
        var frequency = book.frequency();
        var queue = Create.LOGISTICS.getQueuedPromises(frequency);
        if (book.size() == 0 || queue == null || queue.isEmpty()) return true;
        if (Create.LOGISTICS.getUnloadedLinkCount(frequency) != 0 || !loaded(host, frequency, true)) return false;
        var pending = new java.util.HashSet<net.minecraft.world.item.Item>();
        for (var promise : queue.flatten(false)) {
            var stack = promise.promisedStack;
            if (stack.count > 0 && FluidGauges.proxy(stack.stack)) pending.add(stack.stack.getItem());
        }
        if (pending.isEmpty()) return true;
        for (int i = 0; i < book.size(); i++) {
            if (FluidGauges.pausedOutput(book.world(i), pending::contains)) {
                LogisticsManager.getSummaryOfNetwork(frequency, false);
                break;
            }
        }
        return true;
    }

    // getPackager and flashLink can look up neighbours. Preflight their footprint using real links only.
    private static boolean loaded(ServerLevel host, UUID frequency, boolean requireStockLink) {
        boolean found = false;
        for (var link : LogisticallyLinkedBehaviour.getAllPresent(frequency, false)) {
            if (!frequency.equals(link.freqId)) return false;
            if (!(link.blockEntity instanceof PackagerLinkBlockEntity stockLink)) continue;
            found = true;
            if (!(stockLink.getLevel() instanceof ServerLevel level)
                    || host.getServer().getLevel(level.dimension()) != level) return false;
            BlockPos packager = stockLink.getBlockPos().relative(
                    PackagerLinkBlock.getConnectedDirection(stockLink.getBlockState()).getOpposite());
            if (!level.isLoaded(packager.offset(-2, 0, -2)) || !level.isLoaded(packager.offset(2, 0, -2))
                    || !level.isLoaded(packager.offset(-2, 0, 2)) || !level.isLoaded(packager.offset(2, 0, 2)))
                return false;
        }
        return !requireStockLink || found;
    }

    static void checkConnections(FactoryLevel level, FactoryPanelBlockEntity board) {
        for (var panel : board.panels.values()) {
            if (panel.blockEntity != board || panel != board.getBehaviour(FactoryPanelBehaviour.getTypeForSlot(panel.slot)))
                throw new IllegalStateException("Inconsistent gauge behaviour index");
            if (!panel.isActive() || board.restocker) continue;
            int minimum = PanelDevices.custom(panel) && NativeSignals.indexed(panel) ? 0 : 1;
            int cells = panel.activeCraftingArrangement.size();
            // Same units as import and editing. Query the live policy once per filtered resource
            // recipe; only method bindings are cached, since the packager config can change.
            int max = (!panel.targetedBy.isEmpty() || panel.recipeOutput != 1)
                    && FluidGauges.fluid(panel) && !panel.getFilter().isEmpty() ? FluidGauges.batchLimit(panel) : 64;
            if (panel.targetedBy.size() > 9 || !PanelForm.validSize(cells) && !ExtraGrid.valid(cells, AddonPanels.width(panel))
                    || panel.recipeOutput < 1 || panel.recipeOutput > max)
                throw new IllegalStateException("Invalid gauge recipe");
            for (var entry : panel.targetedBy.entrySet()) {
                var edge = entry.getValue();
                var source = FactoryPanelBehaviour.at(level, edge.from);
                if (!entry.getKey().equals(edge.from) || source == panel || source == null
                        || source.getWorld() != level || source.panelBE().restocker || edge.amount < minimum || edge.amount > max)
                    throw new IllegalStateException("Invalid or unavailable gauge input at " + edge.from);
                // Native at(level, connection) otherwise trusts a cached object from another layout.
                if (edge.cachedSource.get() != source) edge.cachedSource.clear();
            }
        }
    }
}
