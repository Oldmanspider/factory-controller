package dev.factorycontroller;

import java.util.List;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.network.protocol.game.ClientboundContainerClosePacket;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;

/** All actions target the open menu. Clients never choose material costs, NBT or refunds. */
record LayoutAction(int menuId, long revision, Kind kind, int row, int scroll, String name) implements CustomPacketPayload {
    enum Kind { NEW, EDIT, DONE, DELETE, UP, DOWN, TOP, BOTTOM, IMPORT, START, PAUSE, VIEW, BACK, CONFIRM, CANCEL }

    private static final Type<LayoutAction> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(FactoryController.MOD_ID, "layout_action"));
    static final StreamCodec<RegistryFriendlyByteBuf, LayoutAction> CODEC =
            StreamCodec.ofMember(LayoutAction::write, LayoutAction::new);

    private LayoutAction(RegistryFriendlyByteBuf buf) {
        this(buf.readVarInt(), buf.readVarLong(), buf.readEnum(Kind.class), buf.readVarInt(), buf.readVarInt(),
                buf.readUtf(LayoutBook.MAX_NAME));
    }

    private void write(RegistryFriendlyByteBuf buf) {
        buf.writeVarInt(menuId).writeVarLong(revision).writeEnum(kind).writeVarInt(row).writeVarInt(scroll).writeUtf(name, LayoutBook.MAX_NAME);
    }

    @Override public Type<LayoutAction> type() { return TYPE; }

    static void register(RegisterPayloadHandlersEvent event) {
        var network = event.registrar("20-panel-schema");
        network.playToClient(Progress.TYPE, Progress.CODEC, (progress, context) -> {
            if (context.player().containerMenu instanceof FactoryControllerMenu menu) menu.accept(progress);
        });
        network.playToServer(AddressQuery.TYPE, AddressQuery.CODEC, (query, context) -> {
            if (context.player() instanceof ServerPlayer player && player.containerMenu instanceof FactoryControllerMenu menu
                    && menu.containerId == query.menu() && menu.stillValid(player)) menu.requestAddress(player, query);
        });
        network.playToClient(AddressQuery.Reply.TYPE, AddressQuery.Reply.CODEC, (reply, context) -> {
            if (context.player().containerMenu instanceof FactoryControllerMenu menu && menu.containerId == reply.request().menu())
                menu.addresses.accept(reply);
        });
        network.playToServer(AddressQuery.Submit.TYPE, AddressQuery.Submit.CODEC, (submit, context) -> {
            if (context.player() instanceof ServerPlayer player && player.containerMenu instanceof FactoryControllerMenu menu
                    && menu.containerId == submit.edit().menuId() && menu.stillValid(player)) menu.submitForm(player, submit);
        });
        network.playToServer(GaugeAction.TYPE, GaugeAction.CODEC, (edit, context) -> {
            if (!edit.fromForm() && context.player() instanceof ServerPlayer player && player.containerMenu instanceof FactoryControllerMenu menu
                    && menu.containerId == edit.menuId() && menu.stillValid(player)) menu.editGauge(player, edit);
        });
        network.playToServer(BlockEdit.TYPE, BlockEdit.CODEC, (edit, context) -> {
            if (context.player() instanceof ServerPlayer player && player.containerMenu instanceof FactoryControllerMenu menu
                    && menu.containerId == edit.menuId && menu.stillValid(player)) menu.editCell(player, edit);
        });
        network.playToServer(TYPE, CODEC, (action, context) -> {
            if (!(context.player() instanceof ServerPlayer player)) return;
            if (player.containerMenu instanceof FactoryControllerMenu menu && menu.containerId == action.menuId) {
                if (menu.stillValid(player)) menu.apply(player, action);
                else player.closeContainer();
            } else if (player.containerMenu == player.inventoryMenu) {
                player.connection.send(new ClientboundContainerClosePacket(action.menuId));
            }
        });
        network.playToClient(State.TYPE, State.CODEC, (state, context) -> {
            if (context.player().containerMenu instanceof FactoryControllerMenu menu && menu.containerId == state.menuId)
                menu.accept(state);
        });
        network.playToClient(PreviewStream.Part.TYPE, PreviewStream.Part.CODEC, (part, context) -> {
            if (context.player().containerMenu instanceof FactoryControllerMenu menu)
                menu.accept(part, context.player().registryAccess());
        });
        network.playToClient(Plan.TYPE, Plan.CODEC, (plan, context) -> {
            if (context.player().containerMenu instanceof FactoryControllerMenu menu) menu.accept(plan);
        });
    }

    // View zero is an import. A preview's 100% marker follows its complete material manifest.
    record Progress(int menu, long revision, int view, int percent) implements CustomPacketPayload {
        static final Type<Progress> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath(FactoryController.MOD_ID, "progress"));
        static final StreamCodec<RegistryFriendlyByteBuf, Progress> CODEC = StreamCodec.ofMember(Progress::write, Progress::new);
        Progress {
            if (view < 0 || percent < 0 || percent > 100) throw new IllegalArgumentException();
        }
        private Progress(RegistryFriendlyByteBuf buf) {
            this(buf.readVarInt(), buf.readVarLong(), buf.readVarInt(), buf.readUnsignedByte());
        }
        private void write(RegistryFriendlyByteBuf buf) {
            buf.writeVarInt(menu).writeVarLong(revision).writeVarInt(view).writeByte(percent);
        }
        @Override public Type<Progress> type() { return TYPE; }
    }

    /** Display only. Confirmation echoes the menu-scoped ticket, never an item or an amount. */
    record Plan(int menuId, long revision, int ticket, MaterialPlan data) implements CustomPacketPayload {
        static final Type<Plan> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath(FactoryController.MOD_ID, "material_plan"));
        static final StreamCodec<RegistryFriendlyByteBuf, Plan> CODEC = StreamCodec.ofMember(Plan::write, Plan::new);
        private Plan(RegistryFriendlyByteBuf buf) {
            this(buf.readVarInt(), buf.readVarLong(), buf.readVarInt(), MaterialPlan.CODEC.decode(buf));
        }
        private void write(RegistryFriendlyByteBuf buf) {
            buf.writeVarInt(menuId).writeVarLong(revision).writeVarInt(ticket);
            MaterialPlan.CODEC.encode(buf, data);
        }
        @Override public Type<Plan> type() { return TYPE; }
    }

    enum Tool { REMOVE, PLACE, REPLACE }

    record BlockEdit(int menuId, int viewId, long revision, BlockPos anchor, Direction face, Tool tool, int slot, Item expected,
                     Vec3 location)
            implements CustomPacketPayload {
        static final Type<BlockEdit> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath(FactoryController.MOD_ID, "cell"));
        static final StreamCodec<RegistryFriendlyByteBuf, BlockEdit> CODEC = StreamCodec.ofMember(BlockEdit::write, BlockEdit::new);
        BlockEdit {
            if (slot < 0 || slot >= Inventory.INVENTORY_SIZE || (tool == Tool.REMOVE
                    ? slot != 0 || expected != Items.AIR : !(expected instanceof BlockItem)))
                throw new IllegalArgumentException("Invalid build selection");
            var offset = location.subtract(Vec3.atCenterOf(anchor));
            if (!(Math.max(Math.abs(offset.x), Math.max(Math.abs(offset.y), Math.abs(offset.z))) <= .500001))
                throw new IllegalArgumentException("Invalid virtual hit");
        }
        private BlockEdit(RegistryFriendlyByteBuf buf) {
            this(buf.readVarInt(), buf.readVarInt(), buf.readVarLong(), buf.readBlockPos(), buf.readEnum(Direction.class),
                    buf.readEnum(Tool.class), buf.readUnsignedByte(), SnapshotCodec.readItem(buf), buf.readVec3());
        }
        private void write(RegistryFriendlyByteBuf buf) {
            buf.writeVarInt(menuId).writeVarInt(viewId).writeVarLong(revision).writeBlockPos(anchor);
            buf.writeEnum(face).writeEnum(tool).writeByte(slot);
            buf.writeVarInt(Item.getId(expected));
            buf.writeVec3(location);
        }
        @Override public Type<BlockEdit> type() { return TYPE; }
    }

    /** Synchronize an open overview in place, without reopening a window someone may have closed. */
    record State(int menuId, long revision, int flags, List<String> names, String message, boolean ack)
            implements CustomPacketPayload {
        static final Type<State> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath(FactoryController.MOD_ID, "layout_state"));
        static final StreamCodec<RegistryFriendlyByteBuf, State> CODEC = StreamCodec.ofMember(State::write, State::new);

        private State(RegistryFriendlyByteBuf buf) {
            this(buf.readVarInt(), buf.readVarLong(), buf.readUnsignedByte(),
                    buf.readList(b -> b.readUtf(LayoutBook.MAX_NAME)), buf.readUtf(64), buf.readBoolean());
        }
        private void write(RegistryFriendlyByteBuf buf) {
            buf.writeVarInt(menuId).writeVarLong(revision).writeByte(flags);
            buf.writeCollection(names, (b, name) -> b.writeUtf(name, LayoutBook.MAX_NAME));
            buf.writeUtf(message, 64).writeBoolean(ack);
        }
        @Override public Type<State> type() { return TYPE; }
    }
}
