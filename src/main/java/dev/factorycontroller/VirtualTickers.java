package dev.factorycontroller;

import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;

import com.simibubi.create.content.contraptions.mounted.CartAssemblerBlockEntity;
import com.simibubi.create.content.kinetics.base.IRotate;
import com.simibubi.create.content.kinetics.base.KineticBlockEntity;
import com.simibubi.create.content.logistics.packagerLink.LogisticallyLinkedBehaviour;
import com.simibubi.create.content.redstone.link.LinkBehaviour;
import com.simibubi.create.content.trains.track.TrackTargetingBehaviour;
import com.simibubi.create.foundation.block.IBE;
import com.simibubi.create.foundation.blockEntity.SmartBlockEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityTicker;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.event.TagsUpdatedEvent;

/** Local runtime only. Geometry, payment and schematic admission never consult the tick blacklist. */
final class VirtualTickers {
    private static final TagKey<Block> DISABLED = TagKey.create(Registries.BLOCK,
            ResourceLocation.fromNamespaceAndPath(FactoryController.MOD_ID, "no_virtual_tick"));
    private record Entry(BlockEntity entity, BlockState state, BlockEntityTicker<BlockEntity> ticker) {}
    private final Map<BlockPos, Entry> entries = new HashMap<>();
    private Entry[] schedule;
    private boolean rejected;
    private static volatile long tagRevision;
    static long rulesVersion() { return tagRevision; }
    private long scheduledRevision;

    static void tagsUpdated(TagsUpdatedEvent event) {
        if (event.shouldUpdateStaticData()) tagRevision++;
    }

    static boolean excluded(BlockState state) {
        if (state.getBlock() instanceof IRotate || state.is(DISABLED)) return true;
        // SpawnerBlockEntity unconditionally casts Level to ServerLevel. Trial spawners and
        // vaults select a client ticker on a non-ServerLevel. Do not run either branch here.
        if (state.is(Blocks.SPAWNER) || state.is(Blocks.TRIAL_SPAWNER) || state.is(Blocks.VAULT)) return true;
        if (state.getBlock() instanceof IBE<?> create) return excludedType(create.getBlockEntityClass());
        return false;
    }

    static boolean excludedType(Class<?> type) {
        // Assembly can dismantle a structure before addFreshEntity. Ordinary item outputs do not
        // warrant a type ban: no inventories are imported, and the level rejects actual spawns.
        return KineticBlockEntity.class.isAssignableFrom(type) || CartAssemblerBlockEntity.class.isAssignableFrom(type);
    }

    private static boolean isolated(BlockEntity entity) {
        if (entity instanceof SmartBlockEntity smart) {
            for (var behaviour : smart.getAllBehaviours()) {
                // Keep local coordinates out of Create's real network managers.
                if (behaviour instanceof LogisticallyLinkedBehaviour
                        || behaviour instanceof LinkBehaviour || behaviour instanceof TrackTargetingBehaviour) return false;
            }
        }
        return true;
    }

    BlockEntity get(BlockPos pos) {
        var entry = entries.get(pos);
        return entry == null || entry.entity.isRemoved() ? null : entry.entity;
    }

    @SuppressWarnings("unchecked")
    private void attach(FactoryLevel level, BlockPos pos, BlockState state, java.util.Set<BlockState> skipped) {
        if (skipped.contains(state)) return;
        if (excluded(state) || !(state.getBlock() instanceof EntityBlock factory)) { skipped.add(state); return; }
        // Never construct from an external id or load an uploaded compound. A no-ticker state
        // (e.g. a barrel) costs one probe, regardless of the number of copies in the layout.
        var entity = factory.newBlockEntity(pos, state);
        if (entity == null) return;
        var type = (BlockEntityType<BlockEntity>) entity.getType();
        if (entity.hasLevel() || !pos.equals(entity.getBlockPos()) || entity.getBlockState() != state || !type.isValid(state))
            throw new IllegalArgumentException("Invalid local block entity at " + pos);
        if (excludedType(entity.getClass()) || !isolated(entity)) { skipped.add(state); return; }
        var ticker = state.getTicker(level, type);
        if (ticker == null) { skipped.add(state); return; }
        if (entries.size() >= FactoryLimits.tickers()) throw new IllegalStateException("Too many virtual block tickers");
        entries.put(pos, new Entry(entity, state, ticker));
        entity.setLevel(level);
    }

    void tick(FactoryLevel level) {
        long revision = tagRevision;
        if (schedule != null && scheduledRevision != revision) clear(level);
        if (schedule == null) {
            scheduledRevision = revision;
            var skipped = java.util.Collections.newSetFromMap(new IdentityHashMap<BlockState, Boolean>());
            level.grid.forEachCandidate((pos, state) -> attach(level, pos, state, skipped));
            schedule = entries.values().toArray(Entry[]::new);
            java.util.Arrays.sort(schedule, java.util.Comparator.comparing(entry -> entry.entity.getBlockPos()));
        }
        var active = schedule;
        for (int i = 0; i < active.length; i++) {
            if (active != schedule || !level.ordersEnabled()) break;
            var entry = active[i];
            if (entry == null) continue;
            var entity = entry.entity;
            if (!DeviceLifetime.live(level, entity, entity.getBlockPos(), entry.state)) { active[i] = null; continue; }
            rejected = false;
            entry.ticker.tick(level, entity.getBlockPos(), entity.getBlockState(), entity);
            // Unknown add-ons have no universal marker. Reject spawns and direct explosions at
            // the level boundary and retire the responsible ticker, not the whole layout.
            if (rejected) active[i] = null;
        }
    }

    void rejectEffect() { rejected = true; }

    void clear(FactoryLevel level) {
        schedule = null;
        for (var entry : entries.values()) DeviceLifetime.detach(level, entry.entity);
        entries.clear();
    }
}
