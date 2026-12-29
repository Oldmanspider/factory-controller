package dev.factorycontroller;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import com.mojang.logging.LogUtils;
import com.simibubi.create.content.equipment.toolbox.ToolboxInventory;
import com.simibubi.create.content.logistics.crate.BottomlessItemHandler;
import com.simibubi.create.content.schematics.requirement.ItemRequirement;
import dev.factorycontroller.FactoryMaterials.Key;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.CompoundContainer;
import net.minecraft.world.RandomizableContainer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.TrappedChestBlockEntity;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.IItemHandlerModifiable;
import net.neoforged.neoforge.items.wrapper.InvWrapper;
import net.neoforged.neoforge.items.wrapper.RangedWrapper;

/** One synchronous, server-thread exchange. Never insert into the world or drop a remainder. */
final class MaterialExchange {
    private static final int MAX_SLOTS = 32_768;
    // Filtered storage can reject every material in every slot. Bound that cross product as well.
    private static final int MAX_REFUND_PROBES = 262_144;

    private MaterialExchange() {}

    static final class UnopenedStorage extends IllegalStateException {}

    // InvWrapper.getStackInSlot opens vanilla loot containers even during a simulation. Do not
    // request their capabilities, including an unloaded or unopened far half of a double chest.
    static void checkStorage(BlockEntity entity, java.util.function.Function<BlockPos, BlockEntity> loaded) {
        if (entity == null) return;
        if (entity instanceof RandomizableContainer loot && loot.getLootTable() != null) throw new UnopenedStorage();
        var state = entity.getBlockState();
        if (state.getBlock() instanceof ChestBlock && state.getValue(ChestBlock.TYPE) != ChestType.SINGLE) {
            var half = loaded.apply(entity.getBlockPos().relative(ChestBlock.getConnectedDirection(state)));
            if (!(half instanceof RandomizableContainer container) || container.getLootTable() != null)
                throw new UnopenedStorage();
        }
    }

    static IItemHandler backpack(Inventory inventory) {
        // Main slots plus hotbar, never armour or offhand. PlayerMainInvWrapper also broadcasts on
        // simulations; publish only the finished exchange, not the state between a debit and a refund.
        return new RangedWrapper(new InvWrapper(inventory), 0, Inventory.INVENTORY_SIZE);
    }

    private static boolean passive(BlockEntity entity) {
        return entity != null && (entity.getClass() == ChestBlockEntity.class || entity.getClass() == TrappedChestBlockEntity.class
                || entity.getClass() == BarrelBlockEntity.class);
    }

    // Machines can react to a simulated insert, immediately consume a refund, compact slots or
    // expose an unrelated inventory. Only accept the exact vanilla provider and backing container.
    static boolean matchesStorage(BlockEntity entity, BlockEntity other, IItemHandler handler) {
        if (!passive(entity) || handler == null || handler.getClass() != InvWrapper.class) return false;
        var container = ((InvWrapper) handler).getInv();
        if (other == null) return container == entity;
        return entity instanceof ChestBlockEntity chest && other instanceof ChestBlockEntity half
                && other.getClass() == entity.getClass() && entity != other
                && container != null && container.getClass() == CompoundContainer.class
                && ((CompoundContainer) container).contains(chest) && ((CompoundContainer) container).contains(half);
    }

    static Collection<IItemHandler> adjacent(FactoryControllerBlockEntity terminal) {
        var level = terminal.getLevel();
        var found = new ArrayList<IItemHandler>();
        var seen = new java.util.HashSet<BlockPos>();
        for (var direction : Direction.values()) {
            var pos = terminal.getBlockPos().relative(direction);
            if (!level.isLoaded(pos) || seen.contains(pos)) continue;
            var entity = level.getBlockEntity(pos);
            if (!passive(entity)) continue;
            checkStorage(entity, at -> level.isLoaded(at) ? level.getBlockEntity(at) : null);
            var state = entity.getBlockState();
            BlockEntity other = null;
            if (state.getBlock() instanceof ChestBlock && state.getValue(ChestBlock.TYPE) != ChestType.SINGLE) {
                other = level.getBlockEntity(pos.relative(ChestBlock.getConnectedDirection(state)));
                if (!passive(other) || other.getClass() != entity.getClass()) continue;
            }
            var handler = level.getCapability(Capabilities.ItemHandler.BLOCK, pos, direction.getOpposite());
            if (!matchesStorage(entity, other, handler)) continue;
            found.add(handler);
            seen.add(pos);
            if (other != null) seen.add(other.getBlockPos());
        }
        return found;
    }

    private record Slot(IItemHandlerModifiable inventory, int index, ItemStack before) {
        ItemStack read() { return inventory.getStackInSlot(index); }
    }
    private record Change(Slot slot, ItemStack after) {}
    private record Purchase(Slot slot, Key key) {}

    /** Positive remainders are missing; negative ones are refunds that cannot be placed. */
    record Assessment(String failure, boolean conditional, Map<Key, Long> remaining) {}
    private record Planned(Assessment result, List<Change> changes) {}

    private static Planned refused() {
        return new Planned(new Assessment("storage_error", false, Map.of()), List.of());
    }

    // Deliberately expose neither a commit operation nor a reusable list of slots to a preview.
    static Assessment inspect(Map<Key, Long> delta, Collection<IItemHandler> inventories) {
        try {
            return plan(delta, inventories).result;
        } catch (RuntimeException failure) {
            LogUtils.getLogger().error("Rejected factory storage inspection", failure);
            return refused().result;
        }
    }

    static String settle(Map<Key, Long> delta, Supplier<Collection<IItemHandler>> inventories) {
        if (delta.isEmpty()) return "";
        try {
            var planned = plan(delta, inventories.get());
            String failure = planned.result.failure();
            return failure.isEmpty() ? commit(planned.changes) : failure;
        } catch (UnopenedStorage unavailable) {
            return "unopened_storage";
        } catch (RuntimeException failure) {
            LogUtils.getLogger().error("Rejected factory material exchange", failure);
            return "storage_error";
        }
    }

    private static Planned plan(Map<Key, Long> delta, Collection<IItemHandler> inventories) {
        if (delta.isEmpty()) return new Planned(new Assessment("", false, Map.of()), List.of());
        for (long n : delta.values()) if (n < -MaterialPlan.MAX_COUNT || n > MaterialPlan.MAX_COUNT) return refused();
        var pending = new LinkedHashMap<>(delta);
        var available = new ArrayList<Slot>();
        var purchases = new ArrayList<Purchase>();
        var changes = new ArrayList<Change>();
        int slots = 0;
        for (var handler : new LinkedHashSet<>(inventories)) {
            // No transaction API in NeoForge 1.21.1. Require a rollback-capable slot view.
            // ToolboxInventory may assign a filter even during simulation and compacts OTHER slots
            // on extraction, so its changes cannot be rolled back by our per-slot contract.
            if (handler instanceof BottomlessItemHandler || handler instanceof ToolboxInventory
                    || !(handler instanceof IItemHandlerModifiable inventory)) continue;
            int count = inventory.getSlots();
            if (count < 0 || count > MAX_SLOTS - slots) return refused();
            slots += count;
            // Reserve each slot only once across all materials. Top up existing stacks first.
            for (int i = 0; i < count; i++) {
                var slot = new Slot(inventory, i, inventory.getStackInSlot(i).copy());
                var current = slot.before;
                if (current.isEmpty()) { available.add(slot); continue; }
                var key = purchaseKey(current, pending);
                long n = pending.getOrDefault(key, 0L);
                if (n > 0) {
                    purchases.add(new Purchase(slot, key));
                } else if (n < 0) {
                    int limit = inventory.getSlotLimit(i);
                    if (limit <= current.getCount()) continue;
                    int added = insertable(slot, key.stack(), (int) Math.min(-n, limit - current.getCount()));
                    if (added == 0) continue;
                    changes.add(new Change(slot, current.copyWithCount(current.getCount() + added)));
                    pending.put(key, n + added);
                }
            }
        }
        // Empty smaller stacks first when making room for refunds. Stable order breaks ties.
        if (pending.values().stream().anyMatch(n -> n < 0))
            purchases.sort(java.util.Comparator.comparingInt(p -> p.slot.before.getCount()));
        for (var purchase : purchases) {
            var slot = purchase.slot;
            var current = slot.before;
            var key = purchase.key;
            long n = pending.get(key);
            if (n <= 0) continue;
            int want = (int) Math.min(n, current.getCount());
            var taken = slot.inventory.extractItem(slot.index, want, true);
            if (taken.isEmpty()) continue;
            if (!ItemStack.isSameItemSameComponents(taken, current) || taken.getCount() > want)
                throw new IllegalStateException("Invalid extraction simulation");
            pending.put(key, n - taken.getCount());
            var left = current.copyWithCount(current.getCount() - taken.getCount());
            if (left.isEmpty()) available.add(slot);
            else changes.add(new Change(slot, left));
        }
        // Missing purchases must not hide a simultaneous refund overflow or consume empty slots.
        var remaining = new LinkedHashMap<Key, Long>();
        pending.forEach((key, n) -> { if (n > 0) remaining.put(key, n); });
        pending.values().removeIf(n -> n >= 0);
        boolean conditional = false;
        int probes = 0;
        for (var slot : available) {
            ItemStack next = ItemStack.EMPTY;
            for (var it = pending.entrySet().iterator(); it.hasNext();) {
                if (++probes > MAX_REFUND_PROBES) return refused();
                var entry = it.next();
                var item = entry.getKey().stack();
                // The key may belong to a shared paid receipt. Never give its stack to a handler.
                if (!slot.inventory.isItemValid(slot.index, item.copy())) continue;
                int qty = (int) Math.min(-entry.getValue(), Math.min(item.getMaxStackSize(), slot.inventory.getSlotLimit(slot.index)));
                // Only the real exchange can simulate insertion after extracting from this slot.
                if (slot.before.isEmpty()) qty = insertable(slot, item, qty);
                if (qty <= 0) continue;
                if (!slot.before.isEmpty()) conditional = true;
                next = item.copyWithCount(qty);
                if (qty == -entry.getValue()) it.remove();
                else entry.setValue(entry.getValue() + qty);
                break;
            }
            if (!slot.before.isEmpty() || !next.isEmpty()) changes.add(new Change(slot, next));
        }
        String failure = !remaining.isEmpty() ? "missing_materials" : pending.isEmpty() ? "" : "no_space";
        remaining.putAll(pending);
        return new Planned(new Assessment(failure, conditional, remaining), changes);
    }

    // Never merge a plain refund into a tuned stack. Only purchases may match by gauge type.
    private static Key purchaseKey(ItemStack current, Map<Key, Long> pending) {
        var exact = new Key(current);
        if (pending.containsKey(exact) || !BuildSelection.tunedGauge(current)) return exact;
        var plain = new Key(new ItemStack(current.getItem()));
        if (pending.getOrDefault(plain, 0L) <= 0) return exact;
        var need = new ItemRequirement.StackRequirement(plain.stack(), ItemRequirement.ItemUseType.CONSUME);
        return need.matches(current) ? plain : exact;
    }

    private static int insertable(Slot slot, ItemStack item, int wanted) {
        int count = Math.min(wanted, item.getMaxStackSize());
        if (count <= 0) return 0;
        var rest = slot.inventory.insertItem(slot.index, item.copyWithCount(count), true);
        if (!rest.isEmpty() && (!ItemStack.isSameItemSameComponents(rest, item) || rest.getCount() > count))
            throw new IllegalStateException("Invalid insertion simulation");
        return count - rest.getCount();
    }

    private static String commit(List<Change> changes) {
        var touched = new ArrayList<Slot>();
        boolean done = false;
        try {
            for (var change : changes) {
                Slot slot = change.slot;
                var before = slot.before;
                var after = change.after;
                if (!ItemStack.matches(before, slot.read())) return "storage_error"; // Includes aliased capabilities.
                touched.add(slot);
                boolean same = ItemStack.isSameItemSameComponents(before, after);
                int take = before.getCount() - (same ? after.getCount() : 0);
                int give = after.getCount() - (same ? before.getCount() : 0);
                if (take > 0 && !ItemStack.matches(slot.inventory.extractItem(slot.index, take, false),
                        before.copyWithCount(take))) return "storage_error";
                if (give > 0 && (insertable(slot, after, give) != give
                        || !slot.inventory.insertItem(slot.index, after.copyWithCount(give), false).isEmpty())) return "no_space";
                if (!ItemStack.matches(after, slot.read())) return "storage_error";
            }
            for (var change : changes) if (!ItemStack.matches(change.after, change.slot.read())) return "storage_error";
            done = true;
            return "";
        } finally {
            if (!done) for (var slot : touched.reversed()) {
                try {
                    if (!ItemStack.matches(slot.before, slot.read())) slot.inventory.setStackInSlot(slot.index, slot.before.copy());
                    if (!ItemStack.matches(slot.before, slot.read())) throw new IllegalStateException("Rollback rejected");
                } catch (RuntimeException failure) {
                    LogUtils.getLogger().error("Could not restore factory material slot {}; inspect the attached storage", slot.index, failure);
                }
            }
        }
    }
}
