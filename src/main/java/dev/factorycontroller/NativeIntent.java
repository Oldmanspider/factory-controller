package dev.factorycontroller;

import java.util.Arrays;
import net.minecraft.network.RegistryFriendlyByteBuf;

/** Only the envelope is loaded without add-ons. No arbitrary class/type id, NBT, inventory or dimension. */
record NativeIntent(NativeFrame.Type device, byte[] bytes) {
    static final int MAX = 2176;
    NativeIntent {
        if (device == null || bytes.length == 0 || bytes.length > MAX) throw new IllegalArgumentException("Native operation size");
        bytes = bytes.clone();
    }
    @Override public byte[] bytes() { return bytes.clone(); }
    @Override public boolean equals(Object other) {
        return other instanceof NativeIntent that && device == that.device && Arrays.equals(bytes, that.bytes);
    }
    @Override public int hashCode() { return 31 * device.hashCode() + Arrays.hashCode(bytes); }
    void write(RegistryFriendlyByteBuf out) { out.writeUtf(device.name(), 64).writeByteArray(bytes); }
    static NativeIntent read(RegistryFriendlyByteBuf in) {
        return new NativeIntent(NativeFrame.Type.valueOf(in.readUtf(64)), in.readByteArray(MAX));
    }
}
