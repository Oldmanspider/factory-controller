package dev.factorycontroller;

import com.simibubi.create.api.registry.SimpleRegistry;
import com.simibubi.create.api.schematic.nbt.SafeNbtWriterRegistry.SafeNbtWriter;
import com.simibubi.create.api.schematic.state.SchematicStateFilter;
import com.simibubi.create.api.schematic.state.SchematicStateFilterRegistry;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlockEntity;
import com.simibubi.create.content.schematics.requirement.ItemRequirement;
import com.simibubi.create.foundation.utility.BlockHelper;
import com.simibubi.create.foundation.utility.CreateLang;
import net.createmod.catnip.nbt.NBTHelper;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

import static dev.factorycontroller.FactoryImporter.require;

/** Create's schematic rules at import time only. Never register virtual exceptions globally. */
final class VirtualSchematic {
    private VirtualSchematic() {}

    private static final ResourceLocation PANEL = ResourceLocation.parse("create:factory_panel");
    private static final SimpleRegistry<BlockEntityType<?>, SafeNbtWriter> EXTRAS = SimpleRegistry.create();
    static {
        EXTRAS.registerProvider(type -> PANEL.equals(BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(type))
                ? VirtualSchematic::writeRecipe : null);
    }

    // Same order as SchematicPrinter.handleCurrentTarget and BlockHelper.placeSchematicBlock.
    // The destination is always empty: a new staging layout with duplicate positions rejected.
    static BlockState placementState(BlockState input) {
        var state = BlockHelper.setZeroAge(input);
        // SimpleRegistry's StateHolder overload only unwraps the owner via a game-time mixin.
        var filter = SchematicStateFilterRegistry.REGISTRY.get(state.getBlock());
        BlockState result = state;
        if (filter != null) result = filter.filterStates(null, state);
        else if (state.getBlock() instanceof SchematicStateFilter own) result = own.filterStates(null, state);
        // A filter may change properties, not reinterpret a different device's NBT.
        require(result != null && result.getBlock() == state.getBlock() && result.hasBlockEntity() == input.hasBlockEntity());
        // BlockHelper.placeSchematicBlock clears this after the registry filter, not inside it.
        result = result.trySetValue(BlockStateProperties.WATERLOGGED, false);
        // Cache the cannon's skip decision per used palette entry. NONE is not INVALID: a belt
        // middle has no bill but still belongs in the layout. Dedicated devices need their BE first.
        if (!SectionCells.device(result) && ItemRequirement.of(result, null).isInvalid())
            return Blocks.AIR.defaultBlockState();
        return result;
    }

    /** Source is a fresh, unpublished BE populated with validated fields, never the uploaded compound. */
    static CompoundTag prepare(BlockEntity source) {
        if (!(source.getLevel() instanceof FactoryLevel level)) throw new IllegalArgumentException("Not a virtual factory");
        var safe = BlockHelper.prepareBlockEntityData(level, source.getBlockState(), source);
        if (safe == null) return null; // An upstream rejection cannot be undone by our local registry.
        var extra = EXTRAS.get(source.getType());
        if (extra != null) extra.writeSafe(source, safe, level.registryAccess());
        return safe;
    }

    private static void writeRecipe(BlockEntity source, CompoundTag target, HolderLookup.Provider registries) {
        var board = (FactoryPanelBlockEntity) source;
        target.putBoolean("Restocker", board.restocker);
        for (var panel : board.panels.values()) {
            String key = CreateLang.asId(panel.slot.name());
            require(target.contains(key, Tag.TAG_COMPOUND) == panel.isActive());
            if (!panel.isActive()) continue;
            var slot = target.getCompound(key);
            require(slot.contains("Filter", Tag.TAG_COMPOUND) && slot.contains("FilterAmount", Tag.TAG_INT)
                    && slot.contains("RecipeAddress", Tag.TAG_STRING) && slot.contains("UpTo", Tag.TAG_BYTE)
                    && slot.contains("RecipeOutput", Tag.TAG_INT) && slot.contains("PromiseClearingInterval", Tag.TAG_INT));
            // Native writeSafe intentionally resets these for a physical cannon. A complete virtual
            // graph needs its original batch size, expiry and validated crafting pattern instead.
            slot.putInt("RecipeOutput", panel.recipeOutput);
            slot.putInt("PromiseClearingInterval", panel.promiseClearingInterval);
            slot.put("Craft", NBTHelper.writeItemList(panel.activeCraftingArrangement, registries));
            slot.remove("Promises");
        }
    }
}
