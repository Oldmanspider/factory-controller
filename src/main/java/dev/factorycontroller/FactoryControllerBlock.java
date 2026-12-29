package dev.factorycontroller;

import java.util.List;

import com.mojang.serialization.MapCodec;
import com.simibubi.create.content.logistics.packagerLink.LogisticallyLinkedBlockItem;
import com.simibubi.create.foundation.block.IBE;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.ItemInteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityTicker;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.storage.loot.LootParams;
import net.minecraft.world.level.storage.loot.parameters.LootContextParams;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;

public final class FactoryControllerBlock extends Block implements IBE<FactoryControllerBlockEntity> {
    public static final MapCodec<FactoryControllerBlock> CODEC = simpleCodec(FactoryControllerBlock::new);

    public FactoryControllerBlock(Properties properties) {
        super(properties);
    }

    @Override
    protected MapCodec<FactoryControllerBlock> codec() {
        return CODEC;
    }

    @Override
    public Class<FactoryControllerBlockEntity> getBlockEntityClass() {
        return FactoryControllerBlockEntity.class;
    }

    @Override
    public BlockEntityType<FactoryControllerBlockEntity> getBlockEntityType() {
        return FactoryController.FACTORY_CONTROLLER_BE.get();
    }

    @Override
    public <T extends BlockEntity> BlockEntityTicker<T> getTicker(Level level, BlockState state, BlockEntityType<T> type) {
        return null;
    }

    @Override
    protected List<ItemStack> getDrops(BlockState state, LootParams.Builder params) {
        // Player mining removes the BE before rolling loot; the context retains the original instance.
        BlockEntity source = params.getOptionalParameter(LootContextParams.BLOCK_ENTITY);
        List<ItemStack> drops = super.getDrops(state, params);
        if (source instanceof FactoryControllerBlockEntity controller) {
            for (ItemStack drop : drops) {
                if (drop.is(asItem())) copyFrequency(drop, controller);
            }
        }
        return drops;
    }

    @Override
    public ItemStack getCloneItemStack(BlockState state, HitResult target, LevelReader level, BlockPos pos, Player player) {
        ItemStack stack = new ItemStack(this);
        if (player != null && player.getAbilities().instabuild && level.getBlockEntity(pos) instanceof FactoryControllerBlockEntity controller)
            copyFrequency(stack, controller);
        return stack;
    }

    static void copyFrequency(ItemStack stack, FactoryControllerBlockEntity controller) {
        CompoundTag tuning = new CompoundTag();
        tuning.putUUID("Freq", controller.frequency());
        BlockItem.setBlockEntityData(stack, controller.getType(), tuning);
    }

    @Override public boolean onDestroyedByPlayer(BlockState state, Level level, BlockPos pos, Player player,
                                                 boolean harvest, FluidState fluid) {
        if (!level.isClientSide && level.getBlockEntity(pos) instanceof FactoryControllerBlockEntity terminal
                && !terminal.mayRemove()) {
            player.displayClientMessage(Component.translatable("gui.factory_controller.unavailable"), true);
            level.sendBlockUpdated(pos, state, state, Block.UPDATE_CLIENTS);
            return false;
        }
        return super.onDestroyedByPlayer(state, level, pos, player, harvest, fluid);
    }

    @Override
    protected void onRemove(BlockState state, Level level, BlockPos pos, BlockState next, boolean moving) {
        IBE.onRemove(state, level, pos, next);
    }

    @Override
    protected ItemInteractionResult useItemOn(ItemStack stack, BlockState state, Level level, BlockPos pos,
                                              Player player, InteractionHand hand, BlockHitResult hit) {
        // Let Create copy the frequency from an existing controller instead of opening its menu.
        return stack.getItem() instanceof LogisticallyLinkedBlockItem
                ? ItemInteractionResult.SKIP_DEFAULT_BLOCK_INTERACTION
                : ItemInteractionResult.PASS_TO_DEFAULT_BLOCK_INTERACTION;
    }

    @Override
    protected InteractionResult useWithoutItem(BlockState state, Level level, BlockPos pos, Player player,
                                                BlockHitResult hit) {
        if (player instanceof ServerPlayer serverPlayer) {
            withBlockEntityDo(level, pos, controller -> FactoryControllerMenu.open(serverPlayer, controller, null, 0));
        }
        return InteractionResult.sidedSuccess(level.isClientSide);
    }
}
