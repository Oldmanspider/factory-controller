package dev.factorycontroller;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock.PanelSlot;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition;
import com.simibubi.create.foundation.blockEntity.behaviour.filtering.FilteringBehaviour;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityTicker;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;

/** Adapter only. Improve constructs the entity, reads/writes the behaviours and runs its own ticker. */
final class Templates {
    static final String ROOT = "com.molox.createimp.block.template_panel.TemplatePanel";
    static final ResourceLocation ID = ResourceLocation.parse("createimp:template_panel");
    private Templates() {}
    static boolean block(BlockState state) { return state.getBlock().getClass().getName().equals(ROOT + "Block"); }
    static boolean entity(BlockEntity be) { return be != null && be.getClass().getName().equals(ROOT + "BlockEntity"); }

    static final class Board {
        final BlockEntity entity;
        final Map<PanelSlot, FilteringBehaviour> slots = new EnumMap<>(PanelSlot.class);
        final Map<PanelSlot, List<FactoryPanelPosition>> inputs = new EnumMap<>(PanelSlot.class);
        final Map<PanelSlot, List<Integer>> amounts = new EnumMap<>(PanelSlot.class);
        final Map<PanelSlot, Integer> outputs = new EnumMap<>(PanelSlot.class);
        private final BlockEntityTicker<BlockEntity> ticker;

        @SuppressWarnings("unchecked")
        Board(BlockEntity entity) {
            this.entity = entity;
            if (!ID.equals(BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(entity.getType()))) throw new AddonPanels.Unsupported("addon_improve");
            bindSlots();
            boolean client = entity.getLevel().isClientSide();
            ticker = client ? null : entity.getBlockState().getTicker(entity.getLevel(), (BlockEntityType<BlockEntity>) entity.getType());
            if (!client && ticker == null) throw new AddonPanels.Unsupported("addon_improve");
        }

        void bindSlots() {
            slots.clear();
            try {
                var panels = (Map<?, ?>) entity.getClass().getField("panels").get(entity);
                for (var e : panels.entrySet()) {
                    if (!(e.getValue() instanceof FilteringBehaviour panel) || !(panel instanceof TemplateOrders.Isolated))
                        throw new AddonPanels.Unsupported("addon_improve");
                    slots.put(PanelSlot.valueOf(((Enum<?>) e.getKey()).name()), panel);
                }
            } catch (ReflectiveOperationException error) { throw new AddonPanels.Unsupported("addon_improve"); }
            if (slots.size() != 4) throw new AddonPanels.Unsupported("addon_improve");
        }

        void read(CompoundTag source, UUID network, HolderLookup.Provider registries) {
            var tag = source.copy();
            for (var slot : slots.keySet()) {
                var name = slot.getSerializedName();
                if (!tag.contains(name)) continue;
                var data = tag.getCompound(name);
                if (!data.contains("Filter", Tag.TAG_COMPOUND) || data.getInt("RecipeOutput") < 1 || data.getInt("RecipeOutput") > 64
                        || data.getList("TargetedBy", Tag.TAG_COMPOUND).size() > 9) throw new IllegalArgumentException("Bad template slot");
                data.putUUID("Freq", network);
            }
            for (var e : slots.entrySet()) {
                var panel = e.getValue();
                panel.read(tag, registries, false);
                var slot = tag.getCompound(e.getKey().getSerializedName());
                if (panel.isActive() == slot.isEmpty() || panel.isActive() && panel.getFilter().isEmpty() != slot.getCompound("Filter").isEmpty())
                    throw new IllegalArgumentException("Template read mismatch");
                var connections = slot.getList("TargetedBy", Tag.TAG_COMPOUND);
                var edges = com.simibubi.create.content.logistics.factoryBoard.FactoryPanelConnection.CODEC.listOf()
                        .parse(net.minecraft.nbt.NbtOps.INSTANCE, connections).getOrThrow();
                try {
                    var nativeEdges = (Map<?, ?>) panel.getClass().getField("targetedBy").get(panel);
                    if (edges.size() != nativeEdges.size()) throw new IllegalArgumentException("Lost template inputs");
                } catch (ReflectiveOperationException error) { throw new AddonPanels.Unsupported("addon_improve"); }
                inputs.put(e.getKey(), edges.stream().map(edge -> edge.from).toList());
                amounts.put(e.getKey(), edges.stream().map(edge -> edge.amount).toList());
                outputs.put(e.getKey(), slot.getInt("RecipeOutput"));
            }
        }
        int stock(PanelSlot slot) {
            try { return Math.max(0, TemplateEdit.Fields.STOCK.getInt(slots.get(slot))); }
            catch (IllegalAccessException error) { throw new AddonPanels.Unsupported("addon_improve"); }
        }
        FactorySnapshot.Gauge preview(PanelSlot slot) {
            var panel = slots.get(slot);
            var key = new FactoryPanelPosition(entity.getBlockPos(), slot);
            try {
                var craft = (List<?>) TemplateEdit.Fields.CRAFT.get(panel);
                return new FactorySnapshot.Gauge(key, panel.getFilter().getItem(), stock(slot), 0, 0, false, false, false,
                        inputs.get(slot), 0, true, outputs.get(slot), amounts.get(slot), List.of(), !craft.isEmpty(), 0, false, false, false,
                        -1, TemplateEdit.Fields.DEMAND.getBoolean(panel), null, FactorySnapshot.Gauge.icons(craft), 0);
            } catch (IllegalAccessException error) { throw new AddonPanels.Unsupported("addon_improve"); }
        }
        void preview(List<FactorySnapshot.Gauge> gauges) {
            for (var slot : slots.keySet()) if (slots.get(slot).isActive()) gauges.add(preview(slot));
        }
        CompoundTag save(HolderLookup.Provider registries) {
            var data = new CompoundTag();
            for (var panel : slots.values()) panel.write(data, registries, false);
            return data.copy();
        }
        int mask() {
            int mask = 0;
            for (var entry : slots.entrySet()) if (entry.getValue().isActive()) mask |= 1 << entry.getKey().ordinal();
            return mask;
        }
        void tick(FactoryLevel level) {
            if (!entity.isRemoved() && entity.getLevel() == level && mask() != 0)
                ticker.tick(level, entity.getBlockPos(), entity.getBlockState(), entity);
        }
    }
}
