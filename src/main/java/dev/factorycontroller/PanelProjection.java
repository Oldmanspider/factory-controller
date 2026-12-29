package dev.factorycontroller;

import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.core.registries.BuiltInRegistries;

/** Only explicit public fields cross the wire. Upstream easyWriteSafe is for schematics, not
 * redaction: e.g. it includes the destination and logistics UUID of an overflow gauge. */
final class PanelProjection {
    // '+' identifies a live field. All other fields are immutable within a single view revision.
    private static final Map<String,List<String>> SCHEMAS = Map.ofEntries(
            Map.entry("integer", List.of("iScrollValue", "+iCount", "+bRedstonePowered")),
            Map.entry("comparator", List.of("iScrollValue", "iComparatorMode", "bAdvanced", "aLeft", "aRight", "+bGatePowered")),
            Map.entry("dial", List.of("fMin", "fMax", "+fValue")),
            Map.entry("expression", List.of("sExpression", "+fOutput")),
            Map.entry("string", List.of("sJoin", "sRegex", "sReplacement", "+sValue")),
            Map.entry("nixie", List.of("+iAxis", "+sInput", "+sGlyph")),
            Map.entry("corner", List.of("aPairPos", "iPairSlot", "iRole", "iToward", "bSecondEdge", "bDrawsCable")),
            Map.entry("filter", List.of("+mFilter", "mCurrentItemStack")),
            Map.entry("overflow", List.of("mFilter", "fStart", "fStop", "+bDraining", "+bPaused", "+iStock")),
            Map.entry("passive", List.of("mFilter", "+iFilterAmount", "+bUpTo", "iextra_gauges$CraftWidth", "iRecipeOutput",
                    "iPromiseClearingInterval", "+iLastLevel", "+iLastPromised", "+iLastUnloadedLinks", "+bSatisfied", "+bPromisedSatisfied")));
    static Set<String> paths() { return SCHEMAS.keySet(); }
    private final NativeFrame.Type type;
    private final CompoundTag fields;
    NativeFrame.Type type() { return type; }
    int mode() { return type.path.equals("comparator") ? (fields.getBoolean("Advanced") ? 1 : 0) : fields.getInt("ScrollValue"); }
    CompoundTag fields() { return fields.copy(); }
    boolean selected() { return !fields.getCompound(type.path.equals("filter") ? "CurrentItemStack" : "Filter").isEmpty(); }
    net.minecraft.world.item.Item icon() {
        String id = fields.getCompound("Filter").getString("id");
        if (id.isEmpty()) id = fields.getCompound("CurrentItemStack").getString("id");
        return id.isEmpty() ? net.minecraft.world.item.Items.AIR : BuiltInRegistries.ITEM.get(net.minecraft.resources.ResourceLocation.parse(id));
    }
    int output() { return type.path.equals("passive") ? fields.getInt("RecipeOutput") : 1; }
    int expiration() { return type.path.equals("passive") ? fields.getInt("PromiseClearingInterval") : -1; }
    private PanelProjection(NativeFrame.Type type, CompoundTag fields) {
        this.type = type;
        this.fields = fields;
    }

    private static String key(String field) { return field.substring(field.startsWith("+") ? 2 : 1); }
    private static char kind(String field) { return field.charAt(field.startsWith("+") ? 1 : 0); }
    static PanelProjection from(NativeFrame.Type type, CompoundTag tag) {
        var clean = new CompoundTag();
        for (var field : SCHEMAS.get(type.path)) {
            var key = key(field);
            if (!tag.contains(key)) continue;
            switch (kind(field)) {
                case 'i' -> clean.putInt(key, tag.getInt(key));
                case 'b' -> clean.putBoolean(key, tag.getBoolean(key));
                case 'f' -> {
                    float value = tag.getFloat(key);
                    if (!Float.isFinite(value)) throw new IllegalArgumentException("Non-finite display value");
                    clean.putFloat(key, value);
                }
                case 's' -> {
                    String text = tag.getString(key);
                    if (text.length() > 1024) throw new IllegalArgumentException("Display text too long");
                    clean.putString(key, text);
                }
                case 'a' -> {
                    int[] values = tag.getIntArray(key);
                    if (values.length > 9 || key.equals("PairPos") && values.length != 3)
                        throw new IllegalArgumentException("Invalid panel array");
                    clean.putIntArray(key, values.clone());
                }
                case 'm' -> {
                    // Only a display representative; never forward stack components or inventory counts.
                    var stack = tag.getCompound(key);
                    var simple = new CompoundTag();
                    if (!stack.isEmpty()) {
                        var id = net.minecraft.resources.ResourceLocation.parse(stack.getString("id"));
                        if (!BuiltInRegistries.ITEM.containsKey(id)) throw new IllegalArgumentException("Missing item");
                        simple.putString("id", id.toString());
                        simple.putInt("count", 1);
                    }
                    clean.put(key, simple);
                }
                default -> throw new IllegalStateException(field);
            }
        }
        return new PanelProjection(type, clean);
    }
    boolean sameConfiguration(PanelProjection other) {
        if (other == null || other.type != type) return false;
        for (var field : SCHEMAS.get(type.path)) if (!field.startsWith("+")) {
            var key = key(field);
            if (!java.util.Objects.equals(fields.get(key), other.fields.get(key))) return false;
        }
        return true;
    }
    @Override public boolean equals(Object other) {
        return other instanceof PanelProjection p && type == p.type && fields.equals(p.fields);
    }
    @Override public int hashCode() { return 31 * type.hashCode() + fields.hashCode(); }

    void write(RegistryFriendlyByteBuf out) {
        for (var field : SCHEMAS.get(type.path)) {
            var key = key(field);
            out.writeBoolean(fields.contains(key));
            if (!fields.contains(key)) continue;
            switch (kind(field)) {
                case 'i' -> out.writeVarInt(fields.getInt(key));
                case 'b' -> out.writeBoolean(fields.getBoolean(key));
                case 'f' -> out.writeFloat(fields.getFloat(key));
                case 's' -> out.writeUtf(fields.getString(key), 1024);
                case 'a' -> out.writeVarIntArray(fields.getIntArray(key));
                case 'm' -> out.writeUtf(fields.getCompound(key).getString("id"), 256);
                default -> throw new IllegalStateException(field);
            }
        }
    }
    static PanelProjection read(NativeFrame.Type type, RegistryFriendlyByteBuf in) {
        var raw = new CompoundTag();
        for (var field : SCHEMAS.get(type.path)) {
            if (!in.readBoolean()) continue;
            var key = key(field);
            switch (kind(field)) {
                case 'i' -> raw.putInt(key, in.readVarInt());
                case 'b' -> raw.putBoolean(key, in.readBoolean());
                case 'f' -> raw.putFloat(key, in.readFloat());
                case 's' -> raw.putString(key, in.readUtf(1024));
                case 'a' -> raw.putIntArray(key, in.readVarIntArray(9));
                case 'm' -> {
                    var item = new CompoundTag();
                    String id = in.readUtf(256);
                    if (!id.isEmpty()) item.putString("id", id);
                    raw.put(key, item);
                }
                default -> throw new IllegalStateException(field);
            }
        }
        return from(type, raw);
    }
}
