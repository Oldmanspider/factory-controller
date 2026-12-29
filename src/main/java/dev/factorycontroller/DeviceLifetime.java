package dev.factorycontroller;

import com.mojang.logging.LogUtils;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;

/** The owner is the actual virtual level, never a dimension key or a block coordinate alone. */
final class DeviceLifetime {
    private DeviceLifetime() {}

    static boolean live(Level owner, BlockEntity entity, BlockPos pos, BlockState state) {
        return entity != null && !entity.isRemoved() && entity.getLevel() == owner
                && entity.getBlockPos().equals(pos) && entity.getBlockState() == state;
    }

    static void detach(Level owner, BlockEntity entity) {
        if (entity == null || entity.getLevel() != owner) return;
        try {
            // SmartBlockEntity must see unload before setRemoved; otherwise it can destroy items
            // or sever links. If unload itself failed, skip that destructive second step.
            if (!entity.isRemoved()) {
                entity.onChunkUnloaded();
                if (entity.getLevel() == owner && !entity.isRemoved()) entity.setRemoved();
            }
        } catch (RuntimeException | LinkageError error) {
            LogUtils.getLogger().warn("Virtual device unload failed at {}", entity.getBlockPos(), error);
        } finally {
            try {
                if (entity.getLevel() == owner) entity.setLevel(null);
            } catch (RuntimeException | LinkageError error) {
                LogUtils.getLogger().warn("Virtual device detach failed at {}", entity.getBlockPos(), error);
            }
        }
    }
}
