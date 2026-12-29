package dev.factorycontroller;

import java.util.List;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.util.StringUtil;

/** Public screen data only. No opaque BE payload, network, private address or pending signal queue. */
record NativeFrame(Type type, String name, int mode, int on, int off, int repeats, List<Integer> colors, int output,
                   PanelProjection projection) {
    // Bind by registered id, not discovery order. Only the original four have a legacy save name.
    static final class Type {
        private static final java.util.Map<String,Type> KNOWN = new java.util.LinkedHashMap<>();
        static final Type PULSE = new Type("pulse", "PULSE"), LED = new Type("led", "LED"),
                COUNTER = new Type("counter", "COUNTER"), LOGIC = new Type("logic", "LOGIC");
        static { for (var path : PanelProjection.paths()) new Type(path, null); }
        final String path;
        private final String legacy;
        private Type(String path, String legacy) {
            this.path = path;
            this.legacy = legacy;
            if (KNOWN.put(name(), this) != null) throw new IllegalStateException("Duplicate device");
        }
        boolean extended() { return legacy == null; }
        String name() { return extended() ? "extra_gauges:" + path : legacy; }
        static Type valueOf(String id) {
            var type = KNOWN.get(id);
            if (type == null) throw new IllegalArgumentException("Unknown native device");
            return type;
        }
        boolean scroll() { return this == COUNTER || this == LOGIC || path.equals("integer") || path.equals("comparator"); }
        boolean stock() { return path.equals("filter") || path.equals("passive") || path.equals("overflow"); }
        boolean feeds(Type sink) {
            if (extended() || sink.extended()) return sink != PULSE && !sink.path.equals("filter");
            return this == PULSE ? sink != PULSE : scroll() && sink == LED;
        }
    }
    NativeFrame(Type type, String name, int mode, int on, int off, int repeats, List<Integer> colors, int output) {
        this(type, name, mode, on, off, repeats, colors, output, null);
    }
    static boolean validName(String name) {
        return name != null && name.length() <= 32 && name.equals(name.strip()) && name.equals(StringUtil.filterText(name))
                && name.codePoints().noneMatch(c -> Character.isISOControl(c) || c >= 0xd800 && c <= 0xdfff);
    }
    private static boolean rgb(int color) { return color >= 0 && color <= 0xffffff; }
    NativeFrame {
        colors = List.copyOf(colors);
        if (type == null || !validName(name) || mode < 0 || output < 0 || type.extended() != (projection != null) || switch (type.path) {
            case "pulse" -> mode >= 6 || on < 1 || on > 72000 || off < 1 || off > 72000 || repeats < 1 || repeats > 999 || !colors.isEmpty() || output > 1;
            case "led" -> mode >= 3 || !rgb(on) || !rgb(off) || !rgb(output) || repeats != 0 || colors.isEmpty() || colors.size() > 8
                    || !colors.stream().allMatch(NativeFrame::rgb);
            case "counter", "logic" -> on != 0 || off != 0 || repeats != 0 || !colors.isEmpty()
                     || (type == Type.COUNTER ? mode > 1024 : mode >= 6 || output > 1);
            default -> projection.type() != type || output > 1 || mode != projection.mode() || on != 0 || off != 0 || repeats != 0 || !colors.isEmpty();
        }) throw new IllegalArgumentException("Invalid native gauge view");
    }

    NativeFrame status(int value) {
        return output == value ? this : new NativeFrame(type, name, mode, on, off, repeats, colors, value, projection);
    }

    void write(RegistryFriendlyByteBuf out) {
        out.writeUtf(type.name(), 64).writeUtf(name, 32);
        if (projection != null) { out.writeBoolean(output != 0); projection.write(out); return; }
        if (type.scroll()) { out.writeVarInt(mode).writeVarInt(output); return; }
        out.writeByte(mode).writeVarInt(on).writeVarInt(off).writeVarInt(repeats);
        out.writeByte(colors.size());
        colors.forEach(out::writeMedium);
        out.writeMedium(output);
    }
    static NativeFrame read(RegistryFriendlyByteBuf in) {
        var type = Type.valueOf(in.readUtf(64));
        var name = in.readUtf(32);
        if (type.extended()) {
            int output = in.readBoolean() ? 1 : 0;
            var projection = PanelProjection.read(type, in);
            return new NativeFrame(type, name, projection.mode(), 0, 0, 0, List.of(), output, projection);
        }
        if (type.scroll()) return new NativeFrame(type, name, in.readVarInt(), 0, 0, 0, List.of(), in.readVarInt());
        int mode = in.readUnsignedByte(), on = in.readVarInt(), off = in.readVarInt(), repeats = in.readVarInt();
        int size = in.readUnsignedByte();
        if (size > 8) throw new IllegalArgumentException("Too many colours");
        var colors = new java.util.ArrayList<Integer>(size);
        for (int i = 0; i < size; i++) colors.add(in.readUnsignedMedium());
        return new NativeFrame(type, name, mode, on, off, repeats, colors, in.readUnsignedMedium());
    }
}
