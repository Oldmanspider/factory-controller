package dev.factorycontroller;

import java.util.Objects;

import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlock.PanelSlot;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition;
import com.simibubi.create.foundation.blockEntity.behaviour.ValueSettingsBehaviour.ValueSettings;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.StringUtil;

/** Layout-relative intents. No real dimension, inventory stack, recipe NBT or frequency on this wire. */
record GaugeAction(int menuId, int viewId, long revision, Kind kind, FactoryPanelPosition target,
                   FactoryPanelPosition source, int value, int hotbar, String text, PanelForm form, NativeIntent intent) implements CustomPacketPayload {
    GaugeAction(int menuId, int viewId, long revision, Kind kind, FactoryPanelPosition target,
                FactoryPanelPosition source, int value, int hotbar, String text, PanelForm form) {
        this(menuId, viewId, revision, kind, target, source, value, hotbar, text, form, null);
    }
    GaugeAction(int menuId, int viewId, long revision, Kind kind, FactoryPanelPosition target,
                FactoryPanelPosition source, int value, int hotbar, String text) {
        this(menuId, viewId, revision, kind, target, source, value, hotbar, text, null);
    }
    enum Kind { FILTER, TARGET, UNIT, ADDRESS, OUTPUT, ADD_SLOT, REMOVE_SLOT, CONNECT, DISCONNECT,
        LINK, UNLINK, CHANNEL, MODE, CLEAR_CRAFT, PICK_FILTER, SETTINGS, CONFIGURE, MOVE, CLEAR_PROMISES, NATIVE }

    // Reserve seven bits for the count and one for the native board row. Both travel in one
    // existing value field so a single release can never apply only half of a new target.
    static final int BOARD_ROWS = 2, BOARD_MAX = 100;
    static int pack(ValueSettings settings) {
        if (settings.row() < 0 || settings.row() >= BOARD_ROWS || settings.value() < 0 || settings.value() > BOARD_MAX)
            throw new IllegalArgumentException("Invalid gauge settings");
        return settings.row() << 7 | settings.value();
    }

    ValueSettings settings() { return new ValueSettings(value >>> 7, value & 127); }

    static final int CLEAR_ADDRESS = 1; // CONFIGURE only: the other form fields change in the same transaction.
    boolean fromForm() { return kind == Kind.CONFIGURE || kind == Kind.ADDRESS
            || kind == Kind.NATIVE && intent.device().path.equals("overflow"); }
    String addressOr(String previous) {
        return kind == Kind.CONFIGURE && text.isEmpty() && value != CLEAR_ADDRESS ? previous : text;
    }

    static final Type<GaugeAction> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath(FactoryController.MOD_ID, "gauge"));
    static final StreamCodec<RegistryFriendlyByteBuf, GaugeAction> CODEC = StreamCodec.ofMember(GaugeAction::write, GaugeAction::new);

    GaugeAction {
        Objects.requireNonNull(target.pos());
        Objects.requireNonNull(target.slot());
        Objects.requireNonNull(source.pos());
        Objects.requireNonNull(source.slot());
        if ((kind == Kind.CONFIGURE) != (form != null) || (kind == Kind.NATIVE) != (intent != null) || form != null && hotbar != -1
                || menuId < 0 || viewId < 0 || revision < 0 || hotbar < -1 || hotbar > 8 || text.length() > 25
                || kind != Kind.ADDRESS && kind != Kind.CONFIGURE && !text.isEmpty() || !text.equals(StringUtil.filterText(text))
                || text.codePoints().anyMatch(cp -> Character.isISOControl(cp) || cp >= 0xd800 && cp <= 0xdfff))
            throw new IllegalArgumentException("Invalid gauge command");
        boolean valid = switch (kind) {
            case TARGET -> value >= 0 && value <= 100;
            case SETTINGS -> hotbar == -1 && source.equals(target) && (value >>> 7) < BOARD_ROWS && (value & 127) <= BOARD_MAX;
            case UNIT, MODE, CHANNEL -> value == 0 || value == 1;
            case CONFIGURE -> value == 0 || value == CLEAR_ADDRESS && text.isEmpty();
            case OUTPUT, CONNECT -> value >= 1 && value <= 64;
            case CLEAR_PROMISES, NATIVE -> value == 0 && hotbar == -1 && source.equals(target);
            case MOVE -> value == 0 && hotbar == -1;
            default -> value == 0;
        };
        if (!valid) throw new IllegalArgumentException("Invalid gauge value");
    }

    private GaugeAction(RegistryFriendlyByteBuf buf) {
        this(buf.readVarInt(), buf.readVarInt(), buf.readVarLong(), buf.readEnum(Kind.class), readPanel(buf),
                readPanel(buf), buf.readVarInt(), buf.readByte(), buf.readUtf(25), buf.readBoolean() ? PanelForm.read(buf) : null,
                buf.readBoolean() ? NativeIntent.read(buf) : null);
    }

    static FactoryPanelPosition readPanel(RegistryFriendlyByteBuf buf) {
        return new FactoryPanelPosition(buf.readBlockPos(), buf.readEnum(PanelSlot.class));
    }

    private void write(RegistryFriendlyByteBuf buf) {
        buf.writeVarInt(menuId).writeVarInt(viewId).writeVarLong(revision).writeEnum(kind);
        buf.writeBlockPos(target.pos()).writeEnum(target.slot());
        buf.writeBlockPos(source.pos()).writeEnum(source.slot());
        buf.writeVarInt(value).writeByte(hotbar);
        buf.writeUtf(text, 25);
        buf.writeBoolean(form != null);
        if (form != null) form.write(buf);
        buf.writeBoolean(intent != null);
        if (intent != null) intent.write(buf);
    }

    @Override public Type<GaugeAction> type() { return TYPE; }
}
