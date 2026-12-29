package dev.factorycontroller;

import java.util.Objects;
import java.util.UUID;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBehaviour;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/** One opening of one native form. No address in preview frames, status deltas or global caches. */
record AddressQuery(int menu, int view, long revision, FactoryPanelPosition key, UUID nonce) implements CustomPacketPayload {
    static final Type<AddressQuery> TYPE = new Type<>(id("address_query"));
    static final StreamCodec<RegistryFriendlyByteBuf, AddressQuery> CODEC = StreamCodec.ofMember(AddressQuery::write, AddressQuery::new);
    private static ResourceLocation id(String path) { return ResourceLocation.fromNamespaceAndPath(FactoryController.MOD_ID, path); }
    @Override public Type<AddressQuery> type() { return TYPE; }

    AddressQuery {
        if (menu < 0 || view < 0 || revision < 0) throw new IllegalArgumentException("Invalid address request");
        Objects.requireNonNull(key);
        Objects.requireNonNull(nonce);
    }
    private AddressQuery(RegistryFriendlyByteBuf buf) {
        this(buf.readVarInt(), buf.readVarInt(), buf.readVarLong(), GaugeAction.readPanel(buf), buf.readUUID());
    }
    private void write(RegistryFriendlyByteBuf buf) {
        buf.writeVarInt(menu).writeVarInt(view).writeVarLong(revision);
        buf.writeBlockPos(key.pos()).writeEnum(key.slot());
        buf.writeUUID(nonce);
    }

    /** Menu-local, single use. Keep the exact opening session, never the private text. */
    static final class Gate {
        private AddressQuery opened;
        private PanelSession session;
        private com.simibubi.create.foundation.blockEntity.behaviour.filtering.FilteringBehaviour source;

        void cancel() { opened = null; session = null; source = null; }

        Reply open(AddressQuery request, PanelSession preview, LayoutBook.Layout row, boolean permitted) {
            cancel();
            String value = permitted && preview.current(row, request.menu, request.view, request.revision)
                    ? request.read(preview.world()) : null;
            if (value != null) {
                opened = request;
                session = preview;
                source = PanelSession.source(preview.world(), request.key());
            }
            return new Reply(request, value);
        }

        boolean consume(Submit submit, LayoutBook.Layout row) {
            if (opened == null || !opened.matches(submit)) return false;
            var request = opened;
            var ticket = session;
            var original = source;
            cancel();
            return ticket.current(row, request.menu, request.view, request.revision)
                    && original != null && original == PanelSession.source(ticket.world(), request.key);
        }
    }

    // Called only after the menu has checked the live player, layout and revision. Null is NOT a blank address.
    String read(FactoryWorld world) {
        if (world == null || world.isClosed() || !world.published() || world.running()) return null;
        var slot = PanelSession.source(world, key);
        if (slot == null) return null;
        String value;
        if (slot instanceof FactoryPanelBehaviour panel) {
            if (PanelDevices.custom(panel) && !PanelDevices.passive(panel)) {
                if (!NativeSlots.type(panel).path.equals("overflow")) return null;
                value = NativeSlots.destination(panel);
            } else value = panel.recipeAddress;
        } else {
            try { value = (String) TemplateEdit.Fields.ADDRESS.get(slot); }
            catch (IllegalAccessException unavailable) { return null; }
        }
        return value != null && GaugeControls.address(value) ? value : null;
    }

    GaugeAction change(String before, String after, PanelForm form, FactoryPanelPosition remove) {
        boolean changed = !Objects.requireNonNull(before).equals(after);
        if (form == null && !changed) return null;
        // Never echo an unchanged address. A mixed edit needs a separate bit to distinguish clear from keep.
        int clear = form != null && changed && after.isEmpty() ? GaugeAction.CLEAR_ADDRESS : 0;
        return new GaugeAction(menu, view, revision, form == null ? GaugeAction.Kind.ADDRESS : GaugeAction.Kind.CONFIGURE,
                key, remove == null ? key : remove, clear, -1, changed ? after : "", form);
    }

    boolean matches(Submit submit) {
        var edit = submit.edit;
        return nonce.equals(submit.nonce) && edit.menuId() == menu && edit.viewId() == view
                && edit.revision() == revision && key.equals(edit.target());
    }

    record Reply(AddressQuery request, String address) implements CustomPacketPayload {
        static final Type<Reply> TYPE = new Type<>(id("address_reply"));
        static final StreamCodec<RegistryFriendlyByteBuf, Reply> CODEC = StreamCodec.ofMember(Reply::write, Reply::new);
        Reply {
            if (address != null && !GaugeControls.address(address)) throw new IllegalArgumentException("Invalid address reply");
        }
        private Reply(RegistryFriendlyByteBuf buf) { this(new AddressQuery(buf), buf.readBoolean() ? buf.readUtf(25) : null); }
        private void write(RegistryFriendlyByteBuf buf) {
            request.write(buf);
            buf.writeBoolean(address != null);
            if (address != null) buf.writeUtf(address, 25);
        }
        @Override public Type<Reply> type() { return TYPE; }
    }

    record Submit(UUID nonce, GaugeAction edit) implements CustomPacketPayload {
        static final Type<Submit> TYPE = new Type<>(id("address_submit"));
        static final StreamCodec<RegistryFriendlyByteBuf, Submit> CODEC = StreamCodec.ofMember(Submit::write, Submit::new);
        Submit { if (!edit.fromForm()) throw new IllegalArgumentException("Not a native form"); }
        private Submit(RegistryFriendlyByteBuf buf) { this(buf.readUUID(), GaugeAction.CODEC.decode(buf)); }
        private void write(RegistryFriendlyByteBuf buf) { buf.writeUUID(nonce); GaugeAction.CODEC.encode(buf, edit); }
        @Override public Type<Submit> type() { return TYPE; }
    }

    static final class Inbox {
        private AddressQuery awaiting;
        private Reply result;
        void begin(AddressQuery query) { awaiting = query; result = null; }
        void cancel() { awaiting = null; result = null; }
        void accept(Reply reply) {
            if (awaiting != null && awaiting.equals(reply.request)) { result = reply; awaiting = null; }
        }
        Reply reply() { return result; }
    }
}
