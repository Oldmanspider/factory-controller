package dev.factorycontroller;

import java.util.UUID;

import com.simibubi.create.content.contraptions.mounted.CartAssemblerBlockEntity;
import com.simibubi.create.content.fluids.drain.ItemDrainBlockEntity;
import com.simibubi.create.content.kinetics.base.KineticBlockEntity;
import com.simibubi.create.content.kinetics.crusher.CrushingWheelControllerBlockEntity;
import com.simibubi.create.content.logistics.chute.ChuteBlockEntity;
import com.simibubi.create.content.logistics.chute.SmartChuteBlockEntity;
import com.simibubi.create.content.logistics.depot.DepotBlockEntity;
import com.simibubi.create.content.logistics.depot.EjectorBlockEntity;
import com.simibubi.create.content.logistics.funnel.FunnelBlockEntity;
import com.simibubi.create.content.logistics.packagePort.frogport.FrogportBlockEntity;
import com.simibubi.create.content.logistics.packager.PackagerBlockEntity;
import com.simibubi.create.content.logistics.tunnel.BrassTunnelBlockEntity;
import com.simibubi.create.content.processing.basin.BasinBlockEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.Explosion;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityTicker;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.event.level.ExplosionEvent;

/** No server, chunks or real explosion. Dispatch the same event to both kinds of level. */
@SuppressWarnings("deprecation")
final class VirtualTickerCheck {
    private static BlockEntityType<Probe> type;
    private static final class Probe extends BlockEntity {
        int ticks, unloads;
        Probe(BlockPos pos, BlockState state) { super(VirtualTickerCheck.type, pos, state); }
        @Override public void onChunkUnloaded() {
            unloads++;
            if (getBlockPos().getX() == 1) throw new NoSuchMethodError("intentional incompatible unload");
            super.onChunkUnloaded();
        }
    }
    private static final class ProbeBlock extends Block implements EntityBlock {
        ProbeBlock() { super(Properties.of()); }
        @Override public BlockEntity newBlockEntity(BlockPos pos, BlockState state) { return new Probe(pos, state); }
        @Override public <T extends BlockEntity> BlockEntityTicker<T> getTicker(Level level, BlockState state,
                                                                               BlockEntityType<T> actual) {
            assert type.equals(actual) && level instanceof FactoryLevel;
            return (local, pos, current, entity) -> {
                assert local == level && current == state && local.getBlockEntity(pos) == entity;
                ((Probe) entity).ticks++;
                if (pos.getX() == 1) assert !local.addFreshEntity(null);
                if (pos.getX() == 2) assert canceled(local);
            };
        }
    }

    private static boolean canceled(Level level) {
        var event = new ExplosionEvent.Start(level, new Explosion(level, null, 0, 0, 0, 1, false,
                Explosion.BlockInteraction.DESTROY));
        FactoryLevel.cancelExplosion(event);
        return event.isCanceled();
    }

    static void run() {
        assert VirtualTickers.excludedType(KineticBlockEntity.class);
        assert VirtualTickers.excludedType(EjectorBlockEntity.class);
        assert VirtualTickers.excludedType(CartAssemblerBlockEntity.class);
        for (var ordinary : java.util.List.of(ChuteBlockEntity.class, SmartChuteBlockEntity.class,
                ItemDrainBlockEntity.class, FunnelBlockEntity.class, DepotBlockEntity.class, BrassTunnelBlockEntity.class,
                BasinBlockEntity.class, CrushingWheelControllerBlockEntity.class, FrogportBlockEntity.class,
                PackagerBlockEntity.class)) assert !VirtualTickers.excludedType(ordinary) : ordinary;
        assert VirtualTickers.excluded(Blocks.SPAWNER.defaultBlockState());
        assert !VirtualTickers.excluded(Blocks.DISPENSER.defaultBlockState());
        assert !VirtualTickers.excluded(Blocks.DROPPER.defaultBlockState());
        ((MappedRegistry<?>) BuiltInRegistries.BLOCK).unfreeze();
        ((MappedRegistry<?>) BuiltInRegistries.BLOCK_ENTITY_TYPE).unfreeze();
        var block = Registry.register(BuiltInRegistries.BLOCK, "test:virtual_tick", new ProbeBlock());
        type = BlockEntityType.Builder.of(Probe::new, block).build(null);
        Registry.register(BuiltInRegistries.BLOCK_ENTITY_TYPE, "test:virtual_tick", type);
        BuiltInRegistries.BLOCK.freeze();
        BuiltInRegistries.BLOCK_ENTITY_TYPE.freeze();

        var host = new TestHost();
        var owner = new FactoryWorld(host, UUID.randomUUID());
        var level = new FactoryLevel(host, owner);
        assert level.getScoreboard() == level.getScoreboard() && level.tickRateManager() == level.tickRateManager();
        try {
            level.getFreeMapId();
            throw new AssertionError("Allocated a real map id");
        } catch (UnsupportedOperationException expected) { }
        var zero = BlockPos.ZERO;
        var tnt = zero.west();
        for (int x = 0; x < 3; x++) assert level.setBlock(zero.east(x), block.defaultBlockState(), 0);
        assert level.setBlock(tnt, Blocks.TNT.defaultBlockState(), 0);
        assert level.setBlock(tnt.west(), Blocks.SPAWNER.defaultBlockState(), 0);
        assert level.setBlock(tnt.below(), Blocks.DROPPER.defaultBlockState(), 0);
        // Build both patterns with the pumpkin last. Neither placement callbacks nor entity ticks
        // should consume their building materials, even after publishing the layout.
        var snow = zero.offset(-18, 0, 5);
        var iron = zero.offset(16, 0, 5);
        for (var base : java.util.List.of(snow, iron)) {
            var material = (base.equals(snow) ? Blocks.SNOW_BLOCK : Blocks.IRON_BLOCK).defaultBlockState();
            assert level.setBlock(base, material, 0) && level.setBlock(base.above(), material, 0);
            if (base.equals(iron)) {
                assert level.setBlock(base.above().east(), material, 0);
                assert level.setBlock(base.above().west(), material, 0);
            }
            assert level.setBlock(base.above(2), Blocks.CARVED_PUMPKIN.defaultBlockState(), 0);
        }
        var original = java.util.Map.copyOf(level.getBlockMap());
        assert original.size() == 14;
        assert !canceled(host) && canceled(level);
        owner.publish();
        level.tickAdditional();
        assert level.getBlockEntity(zero) == null;
        owner.start(Level.OVERWORLD, zero);
        level.tickAdditional();
        level.tickAdditional();
        var normal = (Probe) level.getBlockEntity(zero);
        assert normal.ticks == 2 && ((Probe) level.getBlockEntity(zero.east())).ticks == 1;
        assert ((Probe) level.getBlockEntity(zero.east(2))).ticks == 1;
        assert level.getBlockEntity(tnt.west()) == null && level.getBlockEntity(tnt.below()) == null;
        assert !level.destroyBlock(tnt, true, null, 16) && !level.removeBlock(tnt, false);
        assert !level.destroyBlock(iron, false) && !level.setBlock(snow, Blocks.AIR.defaultBlockState(), 3);
        assert original.equals(level.getBlockMap());
        assert level.getBlockState(tnt).is(Blocks.TNT) && level.getEntityList().isEmpty();
        owner.pause();
        level.tickAdditional();
        assert normal.ticks == 2;
        var incompatible = (Probe) level.getBlockEntity(zero.east());
        var after = (Probe) level.getBlockEntity(zero.east(2));
        DeviceLifetime.detach(host, normal);
        assert normal.unloads == 0 && normal.getLevel() == level;
        owner.start(Level.OVERWORLD, zero);
        level.tickAdditional();
        assert normal.ticks == 3 && after.ticks == 1;
        owner.pause();
        level.close();
        level.close();
        owner.release();
        assert normal.isRemoved() && after.isRemoved();
        for (var probe : java.util.List.of(normal, incompatible, after)) assert !probe.hasLevel() && probe.unloads == 1;
        System.out.println("PASS: virtual lifecycle: foreign owner veto, pause/resume, failing unload isolated and idempotent close");
    }
}
