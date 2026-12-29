package dev.factorycontroller;

import java.util.List;
import java.util.UUID;

import com.simibubi.create.content.logistics.packagerLink.LogisticallyLinkedBehaviour;
import com.simibubi.create.foundation.blockEntity.SmartBlockEntity;
import com.simibubi.create.foundation.blockEntity.behaviour.BlockEntityBehaviour;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;

/** A remote, not a factory host. The Create frequency is the sole account key. */
public final class FactoryControllerBlockEntity extends SmartBlockEntity {
    // Blocks from 0.1–0.3 can be deserialized on a worker before a level is assigned.
    private CompoundTag pendingUpgrade;

    public FactoryControllerBlockEntity(BlockPos pos, BlockState state) {
        super(FactoryController.FACTORY_CONTROLLER_BE.get(), pos, state);
    }

    @Override
    public void addBehaviours(List<BlockEntityBehaviour> behaviours) {
        behaviours.add(new LogisticallyLinkedBehaviour(this, false));
    }

    public UUID frequency() { return getBehaviour(LogisticallyLinkedBehaviour.TYPE).freqId; }

    boolean accountAvailable() {
        return level instanceof ServerLevel host && !isRemoved() && mayRemove()
                && FactoryNetworks.get(host.getServer()).available();
    }

    LayoutBook layouts() {
        if (!(level instanceof ServerLevel host) || isRemoved())
            throw new IllegalStateException("A loaded server terminal is required");
        if (!mayRemove()) throw new IllegalStateException("Legacy factory upgrade pending");
        return FactoryNetworks.get(host.getServer()).book(frequency());
    }

    public int layoutCount() { return layouts().size(); }

    /** Server-side access to the existing layout. This getter does not read or import a schematic. */
    public FactoryWorld getOrCreateFactoryWorld(int layoutIndex) {
        return layouts().world(layoutIndex);
    }

    @Override public void onLoad() {
        super.onLoad();
        tryUpgrade();
    }

    // Run before player removal; destroy() alone would be too late to veto mining on I/O failure.
    boolean mayRemove() {
        tryUpgrade();
        return pendingUpgrade == null;
    }

    private void tryUpgrade() {
        if (pendingUpgrade == null || !(level instanceof ServerLevel host)) return;
        migrate(FactoryNetworks.get(host.getServer()), host.dimension().location() + "/" + worldPosition.asLong(), host.registryAccess());
        if (pendingUpgrade == null) setChanged();
    }

    void migrate(FactoryNetworks networks, String origin, HolderLookup.Provider registries) {
        // Create generates a fresh frequency when the key is missing or malformed. Never migrate
        // into such an account: a retry from the old chunk would get a different receipt.
        if (pendingUpgrade != null && networks.migrate(frequency(), origin, pendingUpgrade, registries)) pendingUpgrade = null;
    }

    @Override
    protected void write(CompoundTag tag, HolderLookup.Provider registries, boolean clientPacket) {
        super.write(tag, registries, clientPacket);
        // Never persist or broadcast a copy of the shared inventory on a terminal.
        if (!clientPacket && pendingUpgrade != null) {
            tag.remove("Freq");
            tag.merge(pendingUpgrade);
        }
    }

    @Override
    protected void read(CompoundTag tag, HolderLookup.Provider registries, boolean clientPacket) {
        super.read(tag, registries, clientPacket);
        if (clientPacket) return;
        pendingUpgrade = null;
        for (String key : List.of("FactoryLayouts", "FactoryLayout", "Items")) {
            Tag old = tag.get(key);
            if (old == null) continue;
            if (pendingUpgrade == null) pendingUpgrade = new CompoundTag();
            pendingUpgrade.put(key, old.copy());
        }
        if (pendingUpgrade != null && tag.contains("Freq")) pendingUpgrade.put("Freq", tag.get("Freq").copy());
    }

    @Override public void removeComponentsFromTag(CompoundTag tag) {
        // Ctrl + pick-block: carry only standard Create tuning, even during an upgrade.
        tag.getAllKeys().removeIf(key -> !key.equals("Freq"));
    }

    @Override public void destroy() {
        // A legacy block can be broken before its queued onLoad. Never remove a remote layout here.
        tryUpgrade();
        super.destroy();
    }
}
