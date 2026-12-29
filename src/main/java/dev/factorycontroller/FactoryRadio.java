package dev.factorycontroller;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

import com.mojang.logging.LogUtils;
import com.simibubi.create.Create;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlockEntity;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelSupportBehaviour;
import com.simibubi.create.content.redstone.link.IRedstoneLinkable;
import com.simibubi.create.content.redstone.link.LinkBehaviour;
import com.simibubi.create.content.redstone.link.RedstoneLinkBlock;
import com.simibubi.create.content.redstone.link.RedstoneLinkBlockEntity;
import com.simibubi.create.content.redstone.link.RedstoneLinkFrequencySlot;
import com.simibubi.create.content.redstone.link.RedstoneLinkNetworkHandler.Frequency;
import com.simibubi.create.foundation.blockEntity.behaviour.ValueBoxTransform;
import net.createmod.catnip.data.Couple;
import net.createmod.catnip.levelWrappers.SchematicLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;

/** Virtual receivers use the same global query as train schedules. Real receivers use Create's range. */
final class FactoryRadio {
    private final Map<BlockPos, Endpoint> links = new HashMap<>();
    private final Map<Couple<Frequency>, Transmitter> live = new HashMap<>();

    // In Create 6.0.10 attachBehaviourLate initializes immediately. LinkBehaviour.initialize,
    // unload, setFrequency and notifySignalChange all enter the static real-world network. Keep
    // the native behaviour bound to its BE but out of that lifecycle (including BE.invalidate).
    private static final class Endpoint {
        final RedstoneLinkBlockEntity entity;
        LinkBehaviour link;

        Endpoint(RedstoneLinkBlockEntity entity) {
            this.entity = entity;
            link = create(entity.getBlockState().getValue(RedstoneLinkBlock.RECEIVER));
            // A native notifyLink normally scans neighbouring blocks and publishes immediately.
            // Coalesce that work until every gauge has ticked, with no neighbouring block I/O.
            entity.panelSupport = new FactoryPanelSupportBehaviour(entity, () -> link.isListening(),
                    () -> entity.getReceivedSignal() > 0, () -> {});
            entity.attachBehaviourLate(entity.panelSupport);
        }

        LinkBehaviour create(boolean receiver) {
            var slots = ValueBoxTransform.Dual.makeSlots(RedstoneLinkFrequencySlot::new);
            return receiver ? LinkBehaviour.receiver(entity, slots, entity::setSignal)
                    : LinkBehaviour.transmitter(entity, slots, entity::getSignal);
        }

        void transmit(int strength) {
            // Catnip constructs a fresh BE, never reads full BE NBT or runs its deferred link
            // factory. Only in this state does transmit just store the native strength.
            if (entity.getSignal() == strength) return;
            if (entity.getBehaviour(LinkBehaviour.TYPE) != null)
                throw new IllegalStateException("Unexpected auto-registering radio behaviour");
            entity.transmit(strength);
        }

        void reset() {
            entity.setSignal(0);
            transmit(0);
        }
    }

    void attach(RedstoneLinkBlockEntity link) {
        if (!(link.getLevel() instanceof FactoryLevel level) || level.radio != this
                || link.getBehaviour(LinkBehaviour.TYPE) != null)
            throw new IllegalArgumentException("Expected a fresh local radio");
        links.put(link.getBlockPos(), new Endpoint(link));
    }

    ItemStack channel(BlockPos pos, int index) {
        if (index != 0 && index != 1) throw new IllegalArgumentException("Invalid frequency slot");
        var endpoint = links.get(pos);
        if (endpoint == null) return ItemStack.EMPTY;
        var key = endpoint.link.getNetworkKey();
        return (index == 0 ? key.getFirst() : key.getSecond()).getStack().copy();
    }

    void configure(BlockPos pos, boolean receiver, ItemStack first, ItemStack last) {
        var registries = links.get(pos).entity.getLevel().registryAccess();
        var tag = new CompoundTag();
        tag.put("FrequencyFirst", first.copyWithCount(1).saveOptional(registries));
        tag.put("FrequencyLast", last.copyWithCount(1).saveOptional(registries));
        restore(pos, receiver, tag, registries);
    }

    void setMode(BlockPos pos, boolean receiver) {
        var endpoint = links.get(pos);
        if (endpoint == null || endpoint.link.isListening() == receiver) return;
        var next = endpoint.create(receiver);
        next.copyItemsFrom(endpoint.link); // Same swap as RedstoneLinkBlockEntity.tick, without registration.
        endpoint.reset();
        endpoint.link = next;
    }

    void forget(BlockPos pos) {
        var removed = links.remove(pos);
        if (removed != null) removed.reset();
    }
    Set<BlockPos> positions() { return java.util.Collections.unmodifiableSet(links.keySet()); }

    boolean powered(BlockPos pos) {
        var endpoint = links.get(pos);
        return endpoint != null && (endpoint.link.isListening() ? endpoint.entity.getReceivedSignal() > 0
                : endpoint.link.getTransmittedStrength() > 0);
    }

    CompoundTag save(BlockPos pos, HolderLookup.Provider registries) {
        var data = new CompoundTag();
        var endpoint = links.get(pos);
        if (endpoint != null) {
            endpoint.link.write(data, registries, false);
            data.remove("LastKnownPosition"); // Keep the existing two-item disk schema.
        }
        return data.copy();
    }

    static void validateMode(BlockState state, CompoundTag savedState) {
        if (!(state.getBlock() instanceof RedstoneLinkBlock)) return;
        // NbtUtils otherwise silently substitutes a transmitter for malformed or missing receiver data.
        var properties = savedState.getCompound("Properties");
        var name = RedstoneLinkBlock.RECEIVER.getName();
        if (!properties.contains(name, Tag.TAG_STRING)
                || !Boolean.toString(state.getValue(RedstoneLinkBlock.RECEIVER)).equals(properties.getString(name)))
            throw new IllegalArgumentException("Missing or invalid wireless mode");
    }

    void restore(BlockPos pos, boolean receiver, CompoundTag tag, HolderLookup.Provider registries) {
        var ops = registries.createSerializationContext(NbtOps.INSTANCE);
        for (String name : java.util.List.of("FrequencyFirst", "FrequencyLast")) {
            BoardData.item(tag.get(name), ops);
            var item = tag.getCompound(name);
            if (!item.isEmpty() && item.getInt("count") != 1)
                throw new IllegalArgumentException("Invalid redstone channel count");
        }
        var endpoint = links.get(pos);
        var next = endpoint.create(receiver);
        next.read(tag, registries, false);
        var key = next.getNetworkKey();
        // Native parseOptional also yields EMPTY for a missing mod item. Don't silently retune.
        if ((!tag.getCompound("FrequencyFirst").isEmpty() && key.getFirst().getStack().getCount() != 1)
                || (!tag.getCompound("FrequencyLast").isEmpty() && key.getSecond().getStack().getCount() != 1))
            throw new IllegalArgumentException("Invalid redstone channel item");
        next.newPosition = true; // Normally armed by initialize(); needed even at local (0,0,0).
        endpoint.reset();
        endpoint.link = next;
    }

    void receive(Collection<FactoryPanelBlockEntity> boards, Predicate<Couple<Frequency>> powered) {
        var received = new HashMap<Couple<Frequency>, Boolean>();
        for (var endpoint : links.values()) {
            var link = endpoint.link;
            if (!link.isAlive()) throw new IllegalStateException("Stale local radio");
            // BE.tick itself also replaces behaviours, writes POWERED and notifies neighbours.
            link.tick();
            endpoint.entity.panelSupport.tick();
            if (link.isListening())
                link.setReceivedStrength(received.computeIfAbsent(link.getNetworkKey(), powered::test) ? 15 : 0);
        }
        for (var board : boards) for (var panel : board.panels.values()) {
            if (!panel.isActive() || PanelDevices.custom(panel)) continue; // native port notifications are local only
            for (var entry : panel.targetedByLinks.entrySet()) {
                var endpoint = links.get(entry.getKey());
                var edge = entry.getValue();
                if (endpoint == null || endpoint.entity.getLevel() != board.getLevel()
                        || !edge.from.pos().equals(entry.getKey()))
                    throw new IllegalStateException("Missing gauge radio interlock");
                if (edge.cachedSource.get() != endpoint.entity.panelSupport) edge.cachedSource.clear();
            }
            panel.checkForRedstoneInput();
        }
    }

    Set<Couple<Frequency>> outputs(Collection<FactoryPanelBlockEntity> boards) {
        Set<Couple<Frequency>> active = new HashSet<>();
        for (var link : links.values()) link.entity.panelSupport.getLinkedPanels().clear();
        for (var board : boards) for (var panel : board.panels.values()) {
            if (!panel.isActive() || PanelDevices.custom(panel)) continue;
            // Create treats an unset filter as satisfied even when the saved count is positive.
            // It can still receive an interlock, but it cannot assert a real stock-ready signal.
            boolean canEmit = !panel.waitingForNetwork && FactoryLogistics.target(panel) > 0;
            for (var pos : panel.targetedByLinks.keySet()) {
                var endpoint = links.get(pos);
                if (endpoint != null && endpoint.entity.getLevel() == board.getLevel()
                        && (endpoint.link.isListening() || canEmit))
                    endpoint.entity.panelSupport.getLinkedPanels().add(panel.getPanelPosition());
            }
        }
        for (var endpoint : links.values()) {
            if (endpoint.link.isListening()) continue;
            endpoint.transmit(Boolean.TRUE.equals(endpoint.entity.panelSupport.shouldBePoweredTristate()) ? 15 : 0);
            if (endpoint.link.getTransmittedStrength() > 0) active.add(endpoint.link.getNetworkKey());
        }
        return active;
    }

    void publish(Collection<FactoryPanelBlockEntity> boards, Level level, BlockPos origin) {
        if (level == null || level.isClientSide || level instanceof SchematicLevel || links.isEmpty()) {
            stopOutput();
            return;
        }
        var active = outputs(boards);
        live.values().removeIf(tx -> {
            if (active.contains(tx.key) && tx.level == level && tx.origin.equals(origin)) return false;
            tx.detach();
            return true;
        });
        for (var key : active) {
            if (live.containsKey(key)) continue;
            var tx = new Transmitter(level, origin, key);
            live.put(key, tx);
            Create.REDSTONE_LINK_NETWORK_HANDLER.addToNetwork(level, tx);
        }
    }

    void stop() {
        stopOutput();
        for (var endpoint : links.values()) endpoint.entity.setSignal(0);
    }

    void close() {
        stop();
        links.clear();
    }

    private void stopOutput() {
        live.values().forEach(Transmitter::detach);
        live.clear();
        for (var endpoint : links.values()) endpoint.transmit(0);
    }

    // Only a signal, not a BE, and never a ticket for the chunk at the broadcast origin.
    private static final class Transmitter implements IRedstoneLinkable {
        private final Level level;
        private final BlockPos origin;
        private final Couple<Frequency> key;
        private boolean alive = true;

        Transmitter(Level level, BlockPos origin, Couple<Frequency> key) {
            this.level = level;
            this.origin = origin.immutable();
            this.key = key;
        }

        void detach() {
            if (!alive) return;
            alive = false;
            var network = Create.REDSTONE_LINK_NETWORK_HANDLER;
            // Create skips its version increment when the last transmitter leaves the channel.
            int before = network.globalPowerVersion.get();
            try {
                network.removeFromNetwork(level, this);
            } catch (RuntimeException failure) {
                // The network invokes other mods' receivers synchronously. Keep detaching other channels.
                LogUtils.getLogger().warn("A receiver failed while withdrawing a factory signal", failure);
            } finally {
                network.globalPowerVersion.compareAndSet(before, before + 1);
            }
        }

        @Override public int getTransmittedStrength() { return alive ? 15 : 0; }
        @Override public void setReceivedStrength(int value) {}
        @Override public boolean isListening() { return false; }
        @Override public boolean isAlive() { return alive; }
        @Override public Couple<Frequency> getNetworkKey() { return key; }
        @Override public BlockPos getLocation() { return origin; }
    }
}
