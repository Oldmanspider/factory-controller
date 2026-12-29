package dev.factorycontroller;

import com.mojang.serialization.Lifecycle;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.worldgen.BootstrapContext;
import net.minecraft.data.worldgen.DimensionTypes;
import net.minecraft.resources.ResourceKey;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.profiling.InactiveProfiler;
import net.minecraft.world.Difficulty;
import net.minecraft.world.TickRateManager;
import net.minecraft.world.damagesource.DamageTypes;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.flag.FeatureFlagSet;
import net.minecraft.world.flag.FeatureFlags;
import net.minecraft.world.item.alchemy.PotionBrewing;
import net.minecraft.world.item.crafting.RecipeManager;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkSource;
import net.minecraft.world.level.dimension.BuiltinDimensionTypes;
import net.minecraft.world.level.entity.LevelEntityGetter;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.saveddata.maps.MapId;
import net.minecraft.world.level.saveddata.maps.MapItemSavedData;
import net.minecraft.world.level.storage.PrimaryLevelData;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.Scoreboard;
import net.minecraft.world.ticks.LevelTickAccess;

/** A real Level for Catnip to wrap, with no backing chunks or block storage. */
final class TestHost extends Level {
    private static final RegistryAccess REGISTRIES = new RegistryAccess.ImmutableRegistryAccess(List.of(
            bootstrap(Registries.DAMAGE_TYPE, DamageTypes::bootstrap),
            bootstrap(Registries.DIMENSION_TYPE, DimensionTypes::bootstrap))).freeze();

    TestHost() {
        this(false);
    }

    TestHost(boolean client) {
        super(new PrimaryLevelData(new LevelSettings("test", GameType.CREATIVE, false, Difficulty.PEACEFUL,
                        false, new GameRules(), WorldDataConfiguration.DEFAULT, Lifecycle.stable()),
                        new WorldOptions(0L, false, false), PrimaryLevelData.SpecialWorldProperty.NONE, Lifecycle.stable()),
                OVERWORLD, REGISTRIES, REGISTRIES.registryOrThrow(Registries.DIMENSION_TYPE)
                        .getHolderOrThrow(BuiltinDimensionTypes.OVERWORLD),
                () -> InactiveProfiler.INSTANCE, client, false, 0L, 0);
    }

    private static <T> Registry<T> bootstrap(ResourceKey<Registry<T>> key, Consumer<BootstrapContext<T>> populate) {
        var registry = new MappedRegistry<>(key, Lifecycle.stable());
        populate.accept(new BootstrapContext<>() {
            @Override
            public Holder.Reference<T> register(ResourceKey<T> id, T value, Lifecycle lifecycle) {
                return registry.register(id, value, new RegistrationInfo(Optional.empty(), lifecycle));
            }

            @Override
            public <S> HolderGetter<S> lookup(ResourceKey<? extends Registry<? extends S>> other) {
                throw new AssertionError("Unexpected registry dependency: " + other);
            }
        });
        return registry;
    }

    private static AssertionError hostAccess() {
        return new AssertionError("Schematic operation escaped to the host level");
    }

    @Override public ChunkSource getChunkSource() { throw hostAccess(); }
    @Override public BlockState getBlockState(BlockPos pos) { throw hostAccess(); }
    @Override public BlockEntity getBlockEntity(BlockPos pos) { throw hostAccess(); }
    @Override public boolean setBlock(BlockPos pos, BlockState state, int flags, int depth) { throw hostAccess(); }
    @Override public void sendBlockUpdated(BlockPos pos, BlockState before, BlockState after, int flags) { throw hostAccess(); }
    @Override public LevelTickAccess<Block> getBlockTicks() { throw hostAccess(); }
    @Override public LevelTickAccess<Fluid> getFluidTicks() { throw hostAccess(); }
    @Override public Holder<Biome> getUncachedNoiseBiome(int x, int y, int z) { throw hostAccess(); }
    @Override public String gatherChunkSourceStats() { return "no chunks"; }
    @Override public List<? extends Player> players() { return List.of(); }
    @Override public Entity getEntity(int id) { return null; }
    @Override protected LevelEntityGetter<Entity> getEntities() { throw hostAccess(); }
    @Override public FeatureFlagSet enabledFeatures() { return FeatureFlags.DEFAULT_FLAGS; }
    @Override public TickRateManager tickRateManager() { throw hostAccess(); }
    @Override public MapItemSavedData getMapData(MapId id) { return null; }
    @Override public void setMapData(MapId id, MapItemSavedData data) { throw hostAccess(); }
    @Override public MapId getFreeMapId() { throw hostAccess(); }
    @Override public Scoreboard getScoreboard() { throw hostAccess(); }
    @Override public RecipeManager getRecipeManager() { throw hostAccess(); }
    @Override public PotionBrewing potionBrewing() { throw hostAccess(); }
    @Override public float getShade(Direction direction, boolean shade) { return 1; }
    @Override public float getDayTimeFraction() { return 0; }
    @Override public float getDayTimePerTick() { return 1; }
    @Override public void setDayTimeFraction(float fraction) { throw hostAccess(); }
    @Override public void setDayTimePerTick(float rate) { throw hostAccess(); }
    @Override public void destroyBlockProgress(int id, BlockPos pos, int progress) { throw hostAccess(); }
    @Override public void levelEvent(Player player, int event, BlockPos pos, int data) { throw hostAccess(); }
    @Override public void gameEvent(Holder<GameEvent> event, Vec3 pos, GameEvent.Context context) { throw hostAccess(); }
    @Override public void playSeededSound(Player player, Entity entity, Holder<SoundEvent> sound,
            SoundSource source, float volume, float pitch, long seed) { throw hostAccess(); }
    @Override public void playSeededSound(Player player, double x, double y, double z, Holder<SoundEvent> sound,
            SoundSource source, float volume, float pitch, long seed) { throw hostAccess(); }
}
