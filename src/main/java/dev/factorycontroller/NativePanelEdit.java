package dev.factorycontroller;

import java.lang.reflect.Method;

import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlockEntity;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition;
import com.simibubi.create.foundation.blockEntity.behaviour.ValueSettingsBehaviour.ValueSettings;
import io.netty.buffer.Unpooled;
import net.liukrast.deployer.lib.logistics.board.AbstractPanelBehaviour;
import net.liukrast.deployer.lib.logistics.board.PanelConfigurationPacket;
import net.liukrast.deployer.lib.logistics.board.PanelRenamePacket;
import net.liukrast.eg.content.logistics.board.CounterPanelBehaviour;
import net.liukrast.eg.content.logistics.board.led.LedPanelBehaviour;
import net.liukrast.eg.content.logistics.board.pulse.PulsePanelBehaviour;
import net.liukrast.eg.networking.LedPanelUpdatePacket;
import net.liukrast.eg.networking.PulsePanelPressPacket;
import net.liukrast.eg.networking.PulsePanelUpdatePacket;
import net.liukrast.eg.networking.ExpressionPanelUpdatePacket;
import net.liukrast.eg.networking.StringPanelUpdatePacket;
import net.liukrast.eg.networking.RangePanelUpdatePacket;
import net.liukrast.eg.networking.ComparatorAdvancedSetupPacket;
import net.liukrast.eg.content.logistics.board.comparator.ComparatorPanelBehaviour;
import net.liukrast.eg.content.logistics.board.range.RangePanel;
import com.simibubi.create.foundation.blockEntity.behaviour.ValueSettingsPacket;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.server.level.ServerPlayer;

/** Optional adapter invoked inside the existing menu transaction. Never call handle(player). */
record NativePanelEdit(Action action, String name, byte[] body) {
    enum Action { PULSE, LED, PRESS, NAME, COUNTER, LOGIC, SCROLL, EXPRESSION, STRING, RANGE, COMPARE }
    private static final int LIMIT = 2048;

    NativePanelEdit {
        if (action == null || !NativeFrame.validName(name)
                || body.length > LIMIT || (action == Action.NAME) != (body.length == 0)
                || (action == Action.PRESS || action == Action.COUNTER || action == Action.LOGIC || action == Action.SCROLL) && !name.isEmpty()) throw new IllegalArgumentException("Invalid panel edit");
        body = body.clone();
    }

    @Override public byte[] body() { return body.clone(); }

    void write(RegistryFriendlyByteBuf out) { out.writeEnum(action).writeUtf(name, 32).writeByteArray(body); }

    static NativePanelEdit read(RegistryFriendlyByteBuf in) {
        return new NativePanelEdit(in.readEnum(Action.class), in.readUtf(32), in.readByteArray(LIMIT));
    }

    NativeIntent intent(NativeFrame.Type device, RegistryAccess registries) {
        var buf = new RegistryFriendlyByteBuf(Unpooled.buffer(32, NativeIntent.MAX), registries);
        try {
            write(buf);
            return new NativeIntent(device, io.netty.buffer.ByteBufUtil.getBytes(buf));
        } finally { buf.release(); }
    }

    static String submit(FactoryWorld world, GaugeAction action, RegistryAccess registries) {
        var buf = new RegistryFriendlyByteBuf(Unpooled.wrappedBuffer(action.intent().bytes()), registries);
        try {
            var edit = read(buf);
            if (buf.isReadable()) return "changed";
            if (edit.action == Action.PRESS && (!(PanelSession.local(world, action.target()) instanceof PulsePanelBehaviour pulse)
                    || !pulse.getMode().isInteractive())) return "changed";
            edit.apply(world, action.target(), registries);
            NativeSlots.capture(PanelSession.local(world, action.target())); // refuse unprojectable edits before exchange
            return "";
        } catch (IllegalArgumentException | IndexOutOfBoundsException | io.netty.handler.codec.DecoderException invalid) {
            return "changed";
        } finally { buf.release(); }
    }

    // The screen already did the parsing, mode selection, colour conversion and ordering. Keep its packet.
    static NativePanelEdit capture(CustomPacketPayload packet, String name, RegistryAccess registries) {
        var out = new RegistryFriendlyByteBuf(Unpooled.buffer(32, LIMIT), registries);
        try {
            Action kind;
            switch (packet) {
                case PulsePanelUpdatePacket pulse -> { kind = Action.PULSE; PulsePanelUpdatePacket.STREAM_CODEC.encode(out, pulse); }
                case LedPanelUpdatePacket led -> { kind = Action.LED; LedPanelUpdatePacket.STREAM_CODEC.encode(out, led); }
                case PulsePanelPressPacket press -> { kind = Action.PRESS; PulsePanelPressPacket.STREAM_CODEC.encode(out, press); }
                case ExpressionPanelUpdatePacket expression -> { kind = Action.EXPRESSION; ExpressionPanelUpdatePacket.STREAM_CODEC.encode(out, expression); }
                case StringPanelUpdatePacket string -> { kind = Action.STRING; StringPanelUpdatePacket.STREAM_CODEC.encode(out, string); }
                case RangePanelUpdatePacket range -> { kind = Action.RANGE; RangePanelUpdatePacket.STREAM_CODEC.encode(out, range); }
                default -> throw new IllegalArgumentException("Not a reviewed panel operation");
            }
            byte[] bytes = new byte[out.readableBytes()];
            out.readBytes(bytes);
            return new NativePanelEdit(kind, name, bytes);
        } finally { out.release(); }
    }

    static boolean supported(AbstractPanelBehaviour panel) {
        return NativeBindings.supportsPage(panel);
    }

    static NativePanelEdit counter(ValueSettings selection) {
        return scroll(NativeFrame.Type.COUNTER, selection);
    }

    static NativePanelEdit scroll(NativeFrame.Type type, ValueSettings selection) {
        if (!type.scroll()) throw new IllegalArgumentException("Not a scroll device");
        // The ordinary four-row board only. Advanced numeric entry uses a different API.
        var bytes = java.nio.ByteBuffer.allocate(8).putInt(selection.row()).putInt(selection.value()).array();
        return new NativePanelEdit(type.extended() ? Action.SCROLL : type == NativeFrame.Type.COUNTER ? Action.COUNTER : Action.LOGIC, "", bytes);
    }

    // The native comparator sends operator + (threshold OR input partition). They must commit together.
    static NativePanelEdit comparator(ComparatorPanelBehaviour panel, CustomPacketPayload first, CustomPacketPayload second,
                                      String name, RegistryAccess registries) {
        var buf = new RegistryFriendlyByteBuf(Unpooled.buffer(64, LIMIT), registries);
        try {
            if (!(first instanceof ValueSettingsPacket op)) throw new IllegalArgumentException("Comparator operator");
            int operator = scalar(buf, panel, op, 1);
            buf.clear();
            if (second instanceof ComparatorAdvancedSetupPacket group && panel.advanced) {
                buf.writeByte(operator).writeBoolean(true);
                ComparatorAdvancedSetupPacket.STREAM_CODEC.encode(buf, group);
            } else {
                int threshold = second instanceof ValueSettingsPacket number ? scalar(buf, panel, number, 2) : panel.value;
                buf.clear();
                buf.writeByte(operator).writeBoolean(false);
                FactoryPanelPosition.STREAM_CODEC.encode(buf, panel.getPanelPosition());
                buf.writeInt(threshold);
            }
            return new NativePanelEdit(Action.COMPARE, name, io.netty.buffer.ByteBufUtil.getBytes(buf));
        } finally { buf.release(); }
    }
    private static int scalar(RegistryFriendlyByteBuf buf, ComparatorPanelBehaviour panel, ValueSettingsPacket packet, int row) {
        ValueSettingsPacket.STREAM_CODEC.encode(buf, packet);
        if (!net.minecraft.core.BlockPos.STREAM_CODEC.decode(buf).equals(panel.getPos()) || buf.readVarInt() != row)
            throw new IllegalArgumentException("Unexpected comparator packet");
        return buf.readVarInt();
    }

    private PanelConfigurationPacket<?> decode(RegistryAccess registries) {
        var in = new RegistryFriendlyByteBuf(Unpooled.wrappedBuffer(body), registries);
        try {
            PanelConfigurationPacket<?> result = switch (action) {
                case PULSE -> PulsePanelUpdatePacket.STREAM_CODEC.decode(in);
                case LED -> LedPanelUpdatePacket.STREAM_CODEC.decode(in);
                case PRESS -> PulsePanelPressPacket.STREAM_CODEC.decode(in);
                case EXPRESSION -> ExpressionPanelUpdatePacket.STREAM_CODEC.decode(in);
                case STRING -> StringPanelUpdatePacket.STREAM_CODEC.decode(in);
                default -> throw new IllegalStateException();
            };
            if (in.isReadable()) throw new IllegalArgumentException("Trailing panel data");
            return result;
        } finally { in.release(); }
    }

    // Resolve exactly the overload that takes an already selected board, not the network entry point.
    private static final class Dispatch {
        static final Method APPLY = bind();
        private static Method bind() {
            try {
                var method = PanelConfigurationPacket.class.getDeclaredMethod("applySettings", ServerPlayer.class, FactoryPanelBlockEntity.class);
                if (method.trySetAccessible()) return method;
                throw new IllegalAccessException("Deployer applySettings not accessible");
            } catch (ReflectiveOperationException error) { throw new IllegalStateException(error); }
        }
    }

    private static final class Rename extends PanelRenamePacket {
        Rename(FactoryPanelPosition target, String name) { super(target, name); }
        void apply(FactoryPanelBlockEntity board) { applySettings(null, board); }
    }

    void apply(FactoryWorld staged, FactoryPanelPosition target, RegistryAccess registries) {
        if (staged == null || staged.isClosed() || staged.running() || staged.published()) throw new IllegalStateException("Not an edit copy");
        if (!(PanelSession.local(staged, target) instanceof AbstractPanelBehaviour panel)
                || panel.panelBE().restocker || !supported(panel))
            throw new IllegalStateException("Stale or foreign panel");
        var board = panel.panelBE();
        if (action == Action.COUNTER || action == Action.LOGIC || action == Action.SCROLL) {
            if (!(panel instanceof net.liukrast.deployer.lib.logistics.board.ScrollPanelBehaviour scroll) || body.length != 8
                    || (action == Action.SCROLL ? !NativeSlots.type(panel).extended() || !NativeSlots.type(panel).scroll()
                            : action == Action.COUNTER ? !(panel instanceof CounterPanelBehaviour)
                            : !(panel instanceof net.liukrast.eg.content.logistics.board.LogicPanelBehaviour)))
                throw new IllegalArgumentException("Wrong scroll device");
            var values = java.nio.ByteBuffer.wrap(body);
            var selection = new ValueSettings(values.getInt(), values.getInt());
            var bounds = scroll.createBoard(null, null);
            if (!PanelGesture.inside(bounds, selection)) throw new IllegalArgumentException("Outside native value board");
            // Use the same native setter, not setValueSettings's player feedback path.
            int value = selection.row() * bounds.maxValue() + selection.value();
            if (scroll.getValue() == value) return;
            scroll.setValue(value);
            if (scroll.getValue() != value) throw new IllegalArgumentException("Native value clamped");
            if (action == Action.LOGIC || action == Action.SCROLL) scroll.checkForRedstoneInput();
            else scroll.notifyOutputs();
            return;
        }
        if (action == Action.COMPARE || action == Action.RANGE) {
            applyCombined(panel, target, registries);
        } else if (action != Action.NAME) {
            if (!switch (action) {
                case LED -> panel instanceof LedPanelBehaviour;
                case PULSE, PRESS -> panel instanceof PulsePanelBehaviour;
                case STRING -> panel instanceof net.liukrast.eg.content.logistics.board.StringPanelBehaviour;
                case EXPRESSION -> panel instanceof net.liukrast.eg.content.logistics.board.ExpressionPanelBehaviour;
                default -> false;
            })
                throw new IllegalArgumentException("Wrong panel type");
            if (action == Action.STRING || action == Action.EXPRESSION) checkText(panel, target, registries);
            var packet = decode(registries);
            if (!target.equals(packet.position)) throw new IllegalArgumentException("Wrong panel position");
            try { Dispatch.APPLY.invoke(packet, null, board); }
            catch (ReflectiveOperationException error) { throw new IllegalStateException("Discard staged panel edit", error); }
        }
        if (action != Action.PRESS && !name.equals(panel.getCustomName())) new Rename(target, name).apply(board);
    }

    private void checkText(AbstractPanelBehaviour panel, FactoryPanelPosition target, RegistryAccess registries) {
        var in = new RegistryFriendlyByteBuf(Unpooled.wrappedBuffer(body), registries);
        try {
            if (!target.equals(FactoryPanelPosition.STREAM_CODEC.decode(in))) throw new IllegalArgumentException("Target");
            in.readUtf(action == Action.STRING ? 128 : 512);
            if (action == Action.STRING) {
                String regex = in.readUtf(128);
                // Never let a virtual layout run arbitrary repeated groups/backreferences on the server thread.
                if (regex.contains("(") || regex.contains(")") || regex.contains("{") || regex.contains("|")
                        || regex.chars().filter(c -> c == '*' || c == '+' || c == '?').count() > 1)
                    throw new IllegalArgumentException("Unsupported regular expression");
                java.util.regex.Pattern.compile(regex);
                in.readUtf(128);
                int size = in.readVarInt();
                if (size < 0 || size > 9 || size != 0 && size != panel.targetedBy.size()) throw new IllegalArgumentException("Order");
                int seen = 0;
                for (int i=0;i<size;i++) {
                    int index = in.readVarInt();
                    if (index < 0 || index >= size || (seen & 1 << index) != 0) throw new IllegalArgumentException("Order index");
                    seen |= 1 << index;
                }
            }
            if (in.isReadable()) throw new IllegalArgumentException("Extra data");
        } finally { in.release(); }
    }

    private void applyCombined(AbstractPanelBehaviour panel, FactoryPanelPosition target, RegistryAccess registries) {
        var in = new RegistryFriendlyByteBuf(Unpooled.wrappedBuffer(body), registries);
        try {
            if (action == Action.RANGE && panel instanceof RangePanel range) {
                if (!target.equals(FactoryPanelPosition.STREAM_CODEC.decode(in))) throw new IllegalArgumentException("Range target");
                float lower = in.readFloat(), upper = in.readFloat();
                boolean inverted = in.readBoolean();
                String address = in.readUtf(256);
                if (!Float.isFinite(lower) || !Float.isFinite(upper) || address.length() > 25 || in.isReadable()
                        || !address.equals(net.minecraft.util.StringUtil.filterText(address))) throw new IllegalArgumentException("Invalid range");
                range.setRange(Math.min(lower, upper), Math.max(lower, upper), inverted, address);
            } else if (action == Action.COMPARE && panel instanceof ComparatorPanelBehaviour c) {
                int op = in.readUnsignedByte();
                if (op > 5 || in.readBoolean() != c.advanced || !target.equals(FactoryPanelPosition.STREAM_CODEC.decode(in)))
                    throw new IllegalArgumentException("Comparator mode/target");
                if (c.advanced) {
                    var seen = new java.util.HashSet<Integer>();
                    int[][] groups = new int[2][];
                    for (int side = 0; side < 2; side++) {
                        int size = in.readVarInt();
                        if (size < 0 || size > 9) throw new IllegalArgumentException("Input list");
                        int[] ids = new int[size];
                        for (int i = 0; i < size; i++) {
                            int index = in.readInt();
                            if (!seen.add(index) || c.targetedBy.values().stream().noneMatch(e -> e.amount == index))
                                throw new IllegalArgumentException("Invalid comparator input");
                            ids[i] = index;
                        }
                        groups[side] = ids;
                    }
                    if (in.isReadable()) throw new IllegalArgumentException("Trailing comparator data");
                    c.right = groups[0];
                    c.left = groups[1];
                } else {
                    if (in.readableBytes() != 4) throw new IllegalArgumentException("Comparator threshold");
                    c.value = in.readInt();
                }
                c.setValueSettings(null, new ValueSettings(1, op), false);
            } else throw new IllegalArgumentException("Wrong range or comparator device");
        } finally { in.release(); }
    }
}
